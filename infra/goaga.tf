# The training experiment uses its own queues and a fixed number of workers.
variable "goaga_enabled" {
  description = "Create the parallel GOA-GA queues and fitness worker service."
  type        = bool
  default     = false
}

variable "goaga_workers" {
  description = "Number of fitness worker containers (try 1, 2, 4, 7)."
  type        = number
  default     = 0
  validation {
    condition     = var.goaga_workers >= 0 && var.goaga_workers <= 10 && floor(var.goaga_workers) == var.goaga_workers
    error_message = "Use 0 to 10 fitness workers."
  }
}

variable "goaga_cpu" {
  description = "CPU units per fitness worker (1024 = 1 vCPU). Kept the same for every run so the comparison is fair."
  type        = number
  default     = 1024
}

variable "goaga_memory" {
  description = "Memory per fitness worker in MB (the training data is held in memory)."
  type        = number
  default     = 4096
}

locals {
  goaga = var.goaga_enabled ? 1 : 0
}

resource "aws_iam_role" "fitness" {
  count = local.goaga
  name  = "${var.project}-fitness"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { Service = "ecs-tasks.amazonaws.com" }
    }]
  })
}

resource "aws_iam_role_policy" "fitness" {
  count = local.goaga
  name  = "${var.project}-fitness"
  role  = aws_iam_role.fitness[0].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["sqs:ReceiveMessage", "sqs:DeleteMessage"]
        Resource = aws_sqs_queue.fitness_jobs[0].arn
      },
      {
        Effect   = "Allow"
        Action   = ["sqs:SendMessage"]
        Resource = aws_sqs_queue.fitness_results[0].arn
      },
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = "${aws_s3_bucket.models.arn}/goaga/*/data.bin.gz"
      }
    ]
  })
}

# Jobs that fail 3 times are moved here instead of being retried forever.
resource "aws_sqs_queue" "fitness_dead_letter" {
  count                     = local.goaga
  name                      = "${var.project}-fitness-jobs-dlq"
  message_retention_seconds = 86400
}

resource "aws_sqs_queue" "fitness_jobs" {
  count                      = local.goaga
  name                       = "${var.project}-fitness-jobs"
  visibility_timeout_seconds = 900 # one forest trains in well under 15 minutes; after that the job is retried
  receive_wait_time_seconds  = 20
  message_retention_seconds  = 86400

  redrive_policy = jsonencode({
    deadLetterTargetArn = aws_sqs_queue.fitness_dead_letter[0].arn
    maxReceiveCount     = 3
  })
}

resource "aws_sqs_queue" "fitness_results" {
  count                     = local.goaga
  name                      = "${var.project}-fitness-results"
  receive_wait_time_seconds = 20
  message_retention_seconds = 86400
}

resource "aws_cloudwatch_log_group" "fitness" {
  count             = local.goaga
  name              = "/ecs/${var.project}-fitness"
  retention_in_days = 7
}

# Same image as the detection worker; only the program it starts is different.
resource "aws_ecs_task_definition" "fitness" {
  count                    = local.goaga
  family                   = "${var.project}-fitness"
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = var.goaga_cpu
  memory                   = var.goaga_memory
  execution_role_arn       = aws_iam_role.service["execution"].arn
  task_role_arn            = aws_iam_role.fitness[0].arn

  container_definitions = jsonencode([{
    name       = "fitness"
    image      = "${aws_ecr_repository.worker.repository_url}:${var.image_tag}"
    essential  = true
    entryPoint = ["java", "-cp", "/app/app.jar:/app/lib/*"]
    command    = ["ids.cloud.FitnessWorker"]
    environment = [
      { name = "JOBS_QUEUE_URL", value = aws_sqs_queue.fitness_jobs[0].url },
      { name = "RESULTS_QUEUE_URL", value = aws_sqs_queue.fitness_results[0].url },
      { name = "DATA_BUCKET", value = aws_s3_bucket.models.id },
      { name = "AWS_REGION", value = var.region },
    ]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.fitness[0].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "fitness"
      }
    }
    stopTimeout = 30
  }])
}

resource "aws_ecs_service" "fitness" {
  count           = local.goaga
  name            = "${var.project}-fitness"
  cluster         = aws_ecs_cluster.main.id
  task_definition = aws_ecs_task_definition.fitness[0].arn
  desired_count   = var.goaga_workers # fixed on purpose: no autoscaling, so each run has exactly N workers
  launch_type     = "FARGATE"
  depends_on      = [aws_iam_role_policy.fitness, aws_iam_role_policy.service]
  lifecycle {
    precondition {
      condition     = var.image_tag != "latest"
      error_message = "Select a versioned image that contains ids.cloud.FitnessWorker."
    }
  }

  network_configuration {
    subnets          = data.aws_subnets.default.ids
    security_groups  = [aws_security_group.worker.id]
    assign_public_ip = true
  }
}

output "fitness_jobs_queue_url" {
  value = one(aws_sqs_queue.fitness_jobs[*].url)
}

output "fitness_results_queue_url" {
  value = one(aws_sqs_queue.fitness_results[*].url)
}
