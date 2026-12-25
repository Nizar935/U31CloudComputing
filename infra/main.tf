# UG-31 Cloud-IDS: cloud infrastructure (Member 2).
#
# Builds: API Gateway + Lambda (Member 3's ingestion code) -> SQS queue + dead-letter queue -> ECS cluster with the
# detection workers on Fargate (image in ECR, model in S3) -> DynamoDB results table -> CloudWatch logs ->
# autoscaling on backlog per worker.
#
# Written for AWS Academy Learner Lab: we cannot create IAM roles there, so everything uses the lab's
# existing "LabRole". In a normal AWS account you would create a separate least-privilege role per service.
#
#   terraform init       download the AWS provider (once)
#   terraform plan       show what would change
#   terraform apply      build or update everything
#   terraform destroy    delete everything (do this after each test session to save credit)

terraform {
  required_version = ">= 1.5"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.0"
    }
  }
}

provider "aws" {
  region = var.region
  default_tags {
    tags = { Project = "UG-31 Cloud-IDS" }
  }
}

# ---------- Things that already exist in the account ----------

data "aws_caller_identity" "me" {}

# Learner Lab's ready-made role. Used by ECS to pull images and write logs, by the workers to use SQS,
# DynamoDB and S3, and by autoscaling.
data "aws_iam_role" "lab" {
  name = "LabRole"
}

# The default network that every AWS account has. Workers get a public IP so they can reach AWS services
# without a NAT gateway (a NAT gateway costs money every hour).
data "aws_vpc" "default" {
  default = true
}

data "aws_subnets" "default" {
  filter {
    name   = "vpc-id"
    values = [data.aws_vpc.default.id]
  }
}

locals {
  account_id = data.aws_caller_identity.me.account_id
  model_file    = "${path.module}/../ug31-cloud-ids/models/ids-model.bin"
  ingestion_jar = "${path.module}/../ingestion/target/traffic-ingestion.jar"
}

# ---------- S3: datasets and trained models ----------

# Learner Lab denies s3:GetBucketObjectLockConfiguration, which Terraform's aws_s3_bucket resource always reads,
# so Terraform cannot manage the bucket itself. The bucket is created once with the AWS CLI
# (aws s3 mb s3://ug31-models-ACCOUNT_ID, see CLOUD.md) and Terraform only looks it up and manages the model
# file inside it. The bucket stays after terraform destroy; it only holds the 3.6 MB model, so it costs almost
# nothing. New S3 buckets block all public access by default.
data "aws_s3_bucket" "models" {
  # Bucket names are global, so the account id makes it unique.
  bucket = "${var.project}-models-${local.account_id}"
}

# Upload Member 1's trained model. Re-uploaded automatically when the file changes.
resource "aws_s3_object" "model" {
  bucket = data.aws_s3_bucket.models.id
  key    = "models/ids-model.bin"
  source = local.model_file
  etag   = filemd5(local.model_file)
}

# ---------- SQS: the queue between the API and the workers ----------

# Records that failed 3 times end up here, so they do not block the main queue.
resource "aws_sqs_queue" "dead_letter" {
  name                      = "${var.project}-records-dlq"
  message_retention_seconds = 1209600 # 14 days, time to look at them
}

resource "aws_sqs_queue" "records" {
  name                       = "${var.project}-records"
  visibility_timeout_seconds = 60     # a taken record is hidden for 60 s; if not deleted by then, it reappears
  receive_wait_time_seconds  = 20     # long polling: fewer empty requests, lower cost
  message_retention_seconds  = 345600 # 4 days

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.dead_letter.arn
    maxReceiveCount     = 3
  })
}

# ---------- DynamoDB: one result per record ----------

# Same layout as Member 3's results-api (PredictionStore.createTable): one row per run + record,
# and an index to list a run's newest results first for the dashboard.
resource "aws_dynamodb_table" "results" {
  name         = "${var.project}-results"
  billing_mode = "PAY_PER_REQUEST" # pay per read/write, nothing when idle
  hash_key     = "runId"
  range_key    = "recordId" # same record twice = same key = no duplicates

  attribute {
    name = "runId"
    type = "S"
  }
  attribute {
    name = "recordId"
    type = "S"
  }
  attribute {
    name = "storedAtMillis"
    type = "N"
  }

  local_secondary_index {
    name            = "byStoredAt"
    range_key       = "storedAtMillis"
    projection_type = "ALL"
  }
}

# ---------- API Gateway + Lambda: the front door (Member 3's code, deployed here) ----------

# Build the jar first:  mvn -f ingestion/pom.xml verify   (makes ingestion/target/traffic-ingestion.jar)
resource "aws_lambda_function" "ingestion" {
  function_name    = "${var.project}-ingestion"
  role             = data.aws_iam_role.lab.arn # Learner Lab: LabRole can send to SQS
  runtime          = "java17"
  handler          = "ids.ingest.IngestionLambda::handleRequest"
  filename         = local.ingestion_jar
  source_code_hash = filebase64sha256(local.ingestion_jar)
  memory_size      = 512
  timeout          = 15

  environment {
    variables = {
      QUEUE_URL = aws_sqs_queue.records.url
    }
  }
}

resource "aws_cloudwatch_log_group" "ingestion" {
  name              = "/aws/lambda/${aws_lambda_function.ingestion.function_name}"
  retention_in_days = 7
}

resource "aws_apigatewayv2_api" "records" {
  name          = "${var.project}-records"
  protocol_type = "HTTP"
}

resource "aws_apigatewayv2_integration" "ingestion" {
  api_id                 = aws_apigatewayv2_api.records.id
  integration_type       = "AWS_PROXY"
  integration_uri        = aws_lambda_function.ingestion.invoke_arn
  payload_format_version = "2.0"
}

resource "aws_apigatewayv2_route" "post_records" {
  api_id    = aws_apigatewayv2_api.records.id
  route_key = "POST /records"
  target    = "integrations/${aws_apigatewayv2_integration.ingestion.id}"
}

resource "aws_apigatewayv2_stage" "default" {
  api_id      = aws_apigatewayv2_api.records.id
  name        = "$default"
  auto_deploy = true
}

# Allow API Gateway to call the Lambda.
resource "aws_lambda_permission" "api" {
  statement_id  = "AllowApiGateway"
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.ingestion.function_name
  principal     = "apigateway.amazonaws.com"
  source_arn    = "${aws_apigatewayv2_api.records.execution_arn}/*/*"
}

# ---------- ECR: where the worker images are stored ----------

resource "aws_ecr_repository" "worker" {
  name                 = "${var.project}-worker"
  image_tag_mutability = "MUTABLE" # 'latest' is moved to each new build
  force_delete         = true

  image_scanning_configuration {
    scan_on_push = true
  }
}

# Keep only the 10 newest images, to stay inside the storage budget.
resource "aws_ecr_lifecycle_policy" "worker" {
  repository = aws_ecr_repository.worker.name
  policy = jsonencode({
    rules = [{
      rulePriority = 1
      description  = "keep 10 images"
      selection    = { tagStatus = "any", countType = "imageCountMoreThan", countNumber = 10 }
      action       = { type = "expire" }
    }]
  })
}

# ---------- ECS: the detection workers on Fargate ----------

resource "aws_cloudwatch_log_group" "worker" {
  name              = "/ecs/${var.project}-worker"
  retention_in_days = 7
}

resource "aws_ecs_cluster" "main" {
  name = "${var.project}-cluster"

  # Container Insights publishes RunningTaskCount, which the autoscaling rule below divides by.
  setting {
    name  = "containerInsights"
    value = "enabled"
  }
}

resource "aws_security_group" "worker" {
  name        = "${var.project}-worker"
  description = "Detection workers: no incoming traffic, outgoing only (to SQS, DynamoDB, S3, ECR)"
  vpc_id      = data.aws_vpc.default.id

  egress {
    from_port   = 0
    to_port     = 0
    protocol    = "-1"
    cidr_blocks = ["0.0.0.0/0"]
  }
}

resource "aws_ecs_task_definition" "worker" {
  family                   = "${var.project}-worker"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.worker_cpu
  memory                   = var.worker_memory
  execution_role_arn       = data.aws_iam_role.lab.arn # lets ECS pull the image and write logs
  task_role_arn            = data.aws_iam_role.lab.arn # lets the worker code use SQS, DynamoDB, S3

  container_definitions = jsonencode([{
    name      = "worker"
    image     = "${aws_ecr_repository.worker.repository_url}:${var.image_tag}"
    essential = true
    environment = [
      { name = "QUEUE_URL", value = aws_sqs_queue.records.url },
      { name = "TABLE_NAME", value = aws_dynamodb_table.results.name },
      { name = "AWS_REGION", value = var.region },
      { name = "MODEL_BUCKET", value = data.aws_s3_bucket.models.id },
      { name = "MODEL_KEY", value = aws_s3_object.model.key },
      { name = "MODEL_VERSION", value = var.model_version },
    ]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.worker.name
        awslogs-region        = var.region
        awslogs-stream-prefix = "worker"
      }
    }
    stopTimeout = 30 # seconds to finish the current batch after SIGTERM
  }])
}

resource "aws_ecs_service" "worker" {
  name            = "${var.project}-worker"
  cluster         = aws_ecs_cluster.main.id
  task_definition = aws_ecs_task_definition.worker.arn
  desired_count   = var.min_workers
  launch_type     = "FARGATE"

  network_configuration {
    subnets          = data.aws_subnets.default.ids
    security_groups  = [aws_security_group.worker.id]
    assign_public_ip = true
  }

  # Autoscaling changes desired_count; don't let the next terraform apply reset it.
  lifecycle {
    ignore_changes = [desired_count]
  }
}

# ---------- Autoscaling: backlog per worker ----------

resource "aws_appautoscaling_target" "worker" {
  service_namespace  = "ecs"
  resource_id        = "service/${aws_ecs_cluster.main.name}/${aws_ecs_service.worker.name}"
  scalable_dimension = "ecs:service:DesiredCount"
  min_capacity       = var.min_workers
  max_capacity       = var.max_workers
  role_arn           = data.aws_iam_role.lab.arn # Learner Lab: autoscaling acts through LabRole
}

# Target tracking: keep (records waiting in the queue) / (running workers) near backlog_target.
# Above it, add workers; below it, remove workers (never outside min/max).
resource "aws_appautoscaling_policy" "backlog_per_worker" {
  name               = "${var.project}-backlog-per-worker"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.worker.service_namespace
  resource_id        = aws_appautoscaling_target.worker.resource_id
  scalable_dimension = aws_appautoscaling_target.worker.scalable_dimension

  target_tracking_scaling_policy_configuration {
    target_value       = var.backlog_target
    scale_out_cooldown = 60  # wait 60 s after adding workers before adding more
    scale_in_cooldown  = 120 # remove workers more slowly than adding them

    customized_metric_specification {
      metrics {
        id          = "m1"
        label       = "records waiting in the queue"
        return_data = false
        metric_stat {
          stat = "Sum"
          metric {
            namespace   = "AWS/SQS"
            metric_name = "ApproximateNumberOfMessagesVisible"
            dimensions {
              name  = "QueueName"
              value = aws_sqs_queue.records.name
            }
          }
        }
      }

      metrics {
        id          = "m2"
        label       = "running workers"
        return_data = false
        metric_stat {
          stat = "Average"
          metric {
            namespace   = "ECS/ContainerInsights"
            metric_name = "RunningTaskCount"
            dimensions {
              name  = "ClusterName"
              value = aws_ecs_cluster.main.name
            }
            dimensions {
              name  = "ServiceName"
              value = aws_ecs_service.worker.name
            }
          }
        }
      }

      metrics {
        id          = "e1"
        label       = "backlog per worker"
        expression  = "m1 / m2"
        return_data = true
      }
    }
  }
}
