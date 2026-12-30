# Opt in for a browser session. Other deployments keep their original single-model setup.
variable "enable_replay" {
  type    = bool
  default = false
}

locals {
  replay_enabled = var.enable_replay && local.browser_count == 1
  other_model    = var.model_version == "selected-features" ? "all-features" : "selected-features"
  replay_file    = "${path.module}/.terraform/heldout-42.csv"
  sender = [for sample in aws_s3_object.replay : {
    name       = "replay"
    image      = "${aws_ecr_repository.worker.repository_url}:${var.image_tag}"
    essential  = true
    entryPoint = ["java", "-cp", "/app/app.jar:/app/lib/*", "ids.replay.ReplayServer"]
    environment = [
      { name = "AWS_REGION", value = var.region },
      { name = "REPLAY_BUCKET", value = sample.bucket },
      { name = "RESULTS_TABLE", value = aws_dynamodb_table.results.name },
      { name = "RECORDS_ENDPOINT", value = "${aws_apigatewayv2_api.records.api_endpoint}/records" },
      { name = "REPLAY_EXPIRES", value = var.browser_access.expires_at },
      { name = "JAVA_TOOL_OPTIONS", value = "-Xmx256m" }
    ]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.dashboard[0].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "replay"
      }
    }
  }]
}

resource "aws_s3_object" "replay" {
  count       = local.replay_enabled ? 1 : 0
  bucket      = aws_s3_bucket.models.id
  key         = "replay/heldout-42.csv"
  source      = local.replay_file
  source_hash = try(filesha256(local.replay_file), null)
  depends_on  = [aws_s3_bucket_public_access_block.models]
  lifecycle {
    precondition {
      condition     = try(filesha256(local.replay_file), "") == "86790359f8f51989f6cbe30a6231e20a162c67268ccc3ef80bcae35163f8a358"
      error_message = "Run New-DashboardSession.ps1 -EnableReplay to prepare the verified seed-42 test rows."
    }
  }
}

resource "aws_iam_role_policy" "replay" {
  count = local.replay_enabled ? 1 : 0
  name  = "${var.project}-replay"
  role  = aws_iam_role.service["dashboard"].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = "s3:GetObject"
        Resource = "${aws_s3_bucket.models.arn}/${aws_s3_object.replay[0].key}"
      },
      {
        Effect   = "Allow"
        Action   = "execute-api:Invoke"
        Resource = "${aws_apigatewayv2_api.records.execution_arn}/$default/POST/records"
      }
    ]
  })
}

resource "aws_apigatewayv2_integration" "replay" {
  count              = local.replay_enabled ? 1 : 0
  api_id             = aws_apigatewayv2_api.browser[0].id
  integration_type   = "HTTP_PROXY"
  integration_method = "POST"
  integration_uri    = aws_lb_listener.dashboard[0].arn
  connection_type    = "VPC_LINK"
  connection_id      = aws_apigatewayv2_vpc_link.dashboard[0].id
  request_parameters = {
    "overwrite:path"       = "$request.path"
    "remove:header.cookie" = ""
  }
}

resource "aws_apigatewayv2_route" "replay" {
  for_each           = local.replay_enabled ? toset(["GET /replay", "POST /replay"]) : toset([])
  api_id             = aws_apigatewayv2_api.browser[0].id
  route_key          = each.value
  authorization_type = "CUSTOM"
  authorizer_id      = aws_apigatewayv2_authorizer.browser[0].id
  target             = "integrations/${each.value == "POST /replay" ? aws_apigatewayv2_integration.replay[0].id : aws_apigatewayv2_integration.browser[0].id}"
  depends_on         = [aws_lambda_permission.browser_check, aws_ecs_service.worker, aws_ecs_service.dashboard]
}
