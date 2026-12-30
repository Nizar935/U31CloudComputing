# Parallel GOA-GA (Member 2): fitness workers on ECS Fargate.
#
# OFF by default: nothing here is created unless goaga_enabled = true, so normal deploys are unchanged.
#
#   terraform apply -var goaga_enabled=true -var goaga_workers=4     # start 4 fitness workers
#   terraform apply -var goaga_enabled=true -var goaga_workers=0     # stop them, keep the queues
#   terraform apply                                                  # remove everything in this file
#
# How it works: ids.Main with fitness=cloud runs GOA-GA (on your laptop) and puts one job per feature subset on the
# fitness-jobs queue. The fitness workers each take a job, train a random forest on that subset, and put the score
# on the fitness-results queue. See PARALLEL-GOAGA.md.
#
# Kept in its own file and only uses names that every version of main.tf has (cluster, worker image, subnets,
# security group), so it works with either version of the infrastructure.

variable "goaga_enabled" {
  description = "Create the parallel GOA-GA queues and fitness worker service."
  type        = bool
  default     = false
}

variable "goaga_workers" {
  description = "Number of fitness worker containers (try 1, 2, 4, 8)."
  type        = number
  default     = 0
  validation {
    condition     = var.goaga_workers >= 0 && var.goaga_workers <= 10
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

variable "goaga_role_name" {
  description = "Existing IAM role for the fitness workers. LabRole in AWS Academy Learner Lab."
  type        = string
  default     = "LabRole"
}

locals {
  goaga        = var.goaga_enabled ? 1 : 0
  goaga_bucket = "${var.project}-models-${local.account_id}" # same bucket as the models
}

data "aws_iam_role" "goaga" {
  count = local.goaga
  name  = var.goaga_role_name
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
  execution_role_arn       = data.aws_iam_role.goaga[0].arn
  task_role_arn            = data.aws_iam_role.goaga[0].arn

  container_definitions = jsonencode([{
    name       = "fitness"
    image      = "${aws_ecr_repository.worker.repository_url}:${var.image_tag}"
    essential  = true
    entryPoint = ["java", "-cp", "/app/app.jar:/app/lib/*"]
    command    = ["ids.cloud.FitnessWorker"]
    environment = [
      { name = "JOBS_QUEUE_URL", value = aws_sqs_queue.fitness_jobs[0].url },
      { name = "RESULTS_QUEUE_URL", value = aws_sqs_queue.fitness_results[0].url },
      { name = "DATA_BUCKET", value = local.goaga_bucket },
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
