# A separate session address. The original API still uses AWS_IAM.
variable "browser_access" {
  type = object({
    code_sha256 = string
    expires_at  = string
  })
  default = null
  validation {
    condition = var.browser_access == null ? true : (
      can(regex("^[0-9a-f]{64}$", var.browser_access.code_sha256)) &&
      can(timecmp(var.browser_access.expires_at, "2026-01-01T00:00:00Z"))
    )
    error_message = "Supply a SHA-256 digest and a UTC expiry time."
  }
}

locals {
  browser_count = var.browser_access == null ? 0 : local.dashboard_count
  browser_name  = "${var.project}-browser"
  browser_jar   = "${path.module}/../results-api/target/results-api.jar"
}

resource "aws_apigatewayv2_api" "browser" {
  count         = local.browser_count
  name          = local.browser_name
  protocol_type = "HTTP"
  lifecycle {
    precondition {
      condition = (
        timecmp(var.browser_access.expires_at, plantimestamp()) > 0 &&
        timecmp(var.browser_access.expires_at, timeadd(plantimestamp(), var.enable_replay ? "3h" : "1h")) <= 0
      )
      error_message = "Choose a future expiry within three hours for replays or one hour for a read-only session."
    }
  }
}

resource "aws_apigatewayv2_stage" "browser" {
  count       = local.browser_count
  api_id      = aws_apigatewayv2_api.browser[0].id
  name        = "$default"
  auto_deploy = true
  default_route_settings {
    throttling_burst_limit = 10
    throttling_rate_limit  = 5
  }
}

# This function verifies the code. It needs no permissions to read data or start tasks.
resource "aws_iam_role" "browser" {
  count = local.browser_count
  name  = local.browser_name
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Action    = "sts:AssumeRole"
      Effect    = "Allow"
      Principal = { Service = "lambda.amazonaws.com" }
    }]
  })
}

resource "aws_lambda_function" "browser" {
  count            = local.browser_count
  function_name    = local.browser_name
  role             = aws_iam_role.browser[0].arn
  runtime          = "java17"
  handler          = "ids.results.BrowserAccess::handleRequest"
  filename         = local.browser_jar
  source_code_hash = try(filebase64sha256(local.browser_jar), null)
  memory_size      = 512
  timeout          = 10
  lifecycle {
    precondition {
      condition     = fileexists(local.browser_jar)
      error_message = "Build results-api with Maven before enabling browser access."
    }
  }
  environment {
    variables = merge({
      CODE_SHA256 = var.browser_access.code_sha256
      EXPIRES_AT  = var.browser_access.expires_at
    }, local.replay_enabled ? { REPLAY_ORIGIN = aws_apigatewayv2_api.browser[0].api_endpoint } : {})
  }
}

resource "aws_lambda_permission" "browser_login" {
  count         = local.browser_count
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.browser[0].function_name
  principal     = "apigateway.amazonaws.com"
  source_arn    = "${aws_apigatewayv2_api.browser[0].execution_arn}/*/*/login"
}

resource "aws_apigatewayv2_integration" "login" {
  count                  = local.browser_count
  api_id                 = aws_apigatewayv2_api.browser[0].id
  integration_type       = "AWS_PROXY"
  integration_uri        = aws_lambda_function.browser[0].invoke_arn
  payload_format_version = "2.0"
}

resource "aws_apigatewayv2_route" "login" {
  for_each  = local.browser_count == 1 ? toset(["GET /login", "POST /login"]) : toset([])
  api_id    = aws_apigatewayv2_api.browser[0].id
  route_key = each.value
  target    = "integrations/${aws_apigatewayv2_integration.login[0].id}"
}

resource "aws_apigatewayv2_authorizer" "browser" {
  count                             = local.browser_count
  api_id                            = aws_apigatewayv2_api.browser[0].id
  name                              = local.browser_name
  authorizer_type                   = "REQUEST"
  authorizer_uri                    = aws_lambda_function.browser[0].invoke_arn
  authorizer_payload_format_version = "2.0"
  enable_simple_responses           = true
  authorizer_result_ttl_in_seconds  = 0
}

resource "aws_lambda_permission" "browser_check" {
  count         = local.browser_count
  action        = "lambda:InvokeFunction"
  function_name = aws_lambda_function.browser[0].function_name
  principal     = "apigateway.amazonaws.com"
  source_arn    = "${aws_apigatewayv2_api.browser[0].execution_arn}/authorizers/${aws_apigatewayv2_authorizer.browser[0].id}"
}

resource "aws_apigatewayv2_integration" "browser" {
  count              = local.browser_count
  api_id             = aws_apigatewayv2_api.browser[0].id
  integration_type   = "HTTP_PROXY"
  integration_method = "GET"
  integration_uri    = aws_lb_listener.dashboard[0].arn
  connection_type    = "VPC_LINK"
  connection_id      = aws_apigatewayv2_vpc_link.dashboard[0].id
  request_parameters = {
    "overwrite:path"       = "$request.path"
    "remove:header.cookie" = ""
  }
}

resource "aws_apigatewayv2_route" "browser" {
  for_each           = local.browser_count == 1 ? toset(["GET /", "GET /dashboard.css"]) : toset([])
  api_id             = aws_apigatewayv2_api.browser[0].id
  route_key          = each.value
  authorization_type = "CUSTOM"
  authorizer_id      = aws_apigatewayv2_authorizer.browser[0].id
  target             = "integrations/${aws_apigatewayv2_integration.browser[0].id}"
  depends_on         = [aws_lambda_permission.browser_check]
}

output "browser_login" {
  value = local.browser_count == 1 ? "${aws_apigatewayv2_api.browser[0].api_endpoint}/login" : null
}
