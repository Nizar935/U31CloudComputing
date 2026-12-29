# UG-31 Cloud-IDS: cloud infrastructure (Member 2).
#
# Builds: API Gateway + Lambda (Member 3's ingestion code) -> SQS queue + dead-letter queue -> ECS cluster with the
# detection workers on Fargate (image in ECR, model in S3) -> DynamoDB results table -> CloudWatch logs ->
# autoscaling on backlog per worker.
#
# See CLOUD.md for startup and shutdown.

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

# Default public subnets let the tasks reach AWS services without a NAT gateway.
data "aws_vpc" "default" {
  default = true
}

data "aws_subnets" "default" {
  filter {
    name   = "vpc-id"
    values = [data.aws_vpc.default.id]
  }
  filter {
    name   = "default-for-az"
    values = ["true"]
  }
}

locals {
  account_id = data.aws_caller_identity.me.account_id
  model_files = {
    selected-features = "ids-model.bin"
    all-features      = "ids-model-all.bin"
  }
  ingestion_jar = "${path.module}/../ingestion/target/traffic-ingestion.jar"
}

# ---------- S3: datasets and trained models ----------

resource "aws_s3_bucket" "models" {
  bucket = "${var.project}-models-${local.account_id}"
}

resource "aws_s3_bucket_public_access_block" "models" {
  bucket                  = aws_s3_bucket.models.id
  block_public_acls       = true
  block_public_policy     = true
  ignore_public_acls      = true
  restrict_public_buckets = true
}

resource "aws_s3_object" "model" {
  for_each    = local.model_files
  bucket      = aws_s3_bucket.models.id
  key         = "models/${each.value}"
  source      = "${path.module}/../ug31-cloud-ids/models/${each.value}"
  source_hash = filesha256("${path.module}/../ug31-cloud-ids/models/${each.value}")
  depends_on  = [aws_s3_bucket_public_access_block.models]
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
  role             = aws_iam_role.service["ingestion"].arn
  depends_on       = [aws_iam_role_policy.service, aws_cloudwatch_log_group.ingestion]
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
  name              = "/aws/lambda/${var.project}-ingestion"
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
  count              = var.run_services ? 1 : 0
  authorization_type = "AWS_IAM"
  api_id             = aws_apigatewayv2_api.records.id
  route_key          = "POST /records"
  target             = "integrations/${aws_apigatewayv2_integration.ingestion.id}"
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
  source_arn    = "${aws_apigatewayv2_api.records.execution_arn}/*/POST/records"
}

# ---------- ECR: where the worker images are stored ----------

resource "aws_ecr_repository" "worker" {
  name                 = "${var.project}-worker"
  image_tag_mutability = "MUTABLE" # 'latest' is moved to each new build
  force_delete         = false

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
  execution_role_arn       = aws_iam_role.service["execution"].arn
  task_role_arn            = aws_iam_role.service["worker"].arn

  container_definitions = jsonencode([{
    name      = "worker"
    image     = "${aws_ecr_repository.worker.repository_url}:${var.image_tag}"
    essential = true
    environment = concat([
      { name = "QUEUE_URL", value = aws_sqs_queue.records.url },
      { name = "TABLE_NAME", value = aws_dynamodb_table.results.name },
      { name = "AWS_REGION", value = var.region },
      { name = "MODEL_BUCKET", value = aws_s3_bucket.models.id },
      { name = "MODEL_KEY", value = aws_s3_object.model[var.model_version].key },
      { name = "MODEL_SHA256", value = aws_s3_object.model[var.model_version].source_hash },
      { name = "MODEL_VERSION", value = var.model_version },
      ], local.replay_enabled ? [
      { name = "SECOND_MODEL_VERSION", value = local.other_model },
      { name = "SECOND_MODEL_KEY", value = aws_s3_object.model[local.other_model].key },
      { name = "SECOND_MODEL_SHA256", value = aws_s3_object.model[local.other_model].source_hash }
    ] : [])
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
  count                 = var.run_services ? 1 : 0
  depends_on            = [aws_iam_role_policy.service]
  wait_for_steady_state = true

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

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
  count              = var.run_services ? 1 : 0
  service_namespace  = "ecs"
  resource_id        = "service/${aws_ecs_cluster.main.name}/${aws_ecs_service.worker[0].name}"
  scalable_dimension = "ecs:service:DesiredCount"
  min_capacity       = var.min_workers
  max_capacity       = var.max_workers
  lifecycle {
    precondition {
      condition     = var.min_workers <= var.max_workers
      error_message = "min_workers cannot exceed max_workers."
    }
  }
}

# Target tracking: keep (records waiting in the queue) / (running workers) near backlog_target.
# Above it, add workers; below it, remove workers (never outside min/max).
resource "aws_appautoscaling_policy" "backlog_per_worker" {
  count              = var.run_services ? 1 : 0
  name               = "${var.project}-backlog-per-worker"
  policy_type        = "TargetTrackingScaling"
  service_namespace  = aws_appautoscaling_target.worker[0].service_namespace
  resource_id        = aws_appautoscaling_target.worker[0].resource_id
  scalable_dimension = aws_appautoscaling_target.worker[0].scalable_dimension

  target_tracking_scaling_policy_configuration {
    target_value       = var.backlog_target
    disable_scale_in   = false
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
              value = aws_ecs_service.worker[0].name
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
