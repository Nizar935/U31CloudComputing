# ECS uses the execution role to start containers. The running Java processes
# only receive the permissions assigned to their own task roles.
locals {
  principals = {
    ingestion = "lambda.amazonaws.com"
    execution = "ecs-tasks.amazonaws.com"
    worker    = "ecs-tasks.amazonaws.com"
    dashboard = "ecs-tasks.amazonaws.com"
  }
  policies = {
    ingestion = [
      {
        Effect   = "Allow"
        Action   = ["sqs:SendMessage"]
        Resource = aws_sqs_queue.records.arn
      },
      {
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.ingestion.arn}:*"
      }
    ]
    execution = [
      {
        Effect   = "Allow"
        Action   = ["ecr:GetAuthorizationToken"]
        Resource = "*"
      },
      {
        Effect   = "Allow"
        Action   = ["ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer", "ecr:BatchCheckLayerAvailability"]
        Resource = [aws_ecr_repository.worker.arn, aws_ecr_repository.dashboard.arn]
      },
      {
        Effect = "Allow"
        Action = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = concat(["${aws_cloudwatch_log_group.worker.arn}:*"], [
          for group in aws_cloudwatch_log_group.dashboard : "${group.arn}:*"
        ], [for group in aws_cloudwatch_log_group.fitness : "${group.arn}:*"])
      }
    ]
    worker = [
      {
        Effect   = "Allow"
        Action   = ["sqs:ReceiveMessage", "sqs:DeleteMessage"]
        Resource = aws_sqs_queue.records.arn
      },
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject"]
        Resource = [for file in aws_s3_object.model : "${aws_s3_bucket.models.arn}/${file.key}"]
      },
      {
        Effect   = "Allow"
        Action   = ["dynamodb:PutItem"]
        Resource = aws_dynamodb_table.results.arn
      }
    ]
    dashboard = [{
      Effect   = "Allow"
      Action   = ["dynamodb:GetItem", "dynamodb:Query", "dynamodb:Scan"]
      Resource = [aws_dynamodb_table.results.arn, "${aws_dynamodb_table.results.arn}/index/byStoredAt"]
    }]
  }
}

# Only the running dashboard needs read access to London metric data.
resource "aws_iam_role_policy" "metrics" {
  count = local.dashboard_count
  name  = "${var.project}-worker-metrics"
  role  = aws_iam_role.service["dashboard"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = ["cloudwatch:GetMetricData"]
      Resource  = "*"
      Condition = { StringEquals = { "aws:RequestedRegion" = var.region } }
    }]
  })
}

resource "aws_iam_role" "service" {
  for_each = local.principals
  name     = "${var.project}-${each.key}"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { Service = each.value }
    }]
  })
}

resource "aws_iam_role_policy" "service" {
  for_each = local.principals
  name     = "${var.project}-${each.key}"
  role     = aws_iam_role.service[each.key].id
  policy = jsonencode({
    Version   = "2012-10-17"
    Statement = local.policies[each.key]
  })
}
