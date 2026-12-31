# Set dashboard = { image_tag = "<commit>" } in terraform.tfvars for a test.
variable "dashboard" {
  type    = object({ image_tag = string })
  default = null

  validation {
    condition     = var.dashboard == null ? true : can(regex("^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}$", var.dashboard.image_tag))
    error_message = "Provide the dashboard image tag pushed to ECR."
  }
}

locals {
  dashboard_count = var.run_services && var.dashboard != null ? 1 : 0
  dashboard_name  = "${var.project}-dashboard"
  dashboard_port  = 8081
}

resource "aws_ecr_repository" "dashboard" {
  name                 = local.dashboard_name
  image_tag_mutability = "IMMUTABLE"

  image_scanning_configuration {
    scan_on_push = true
  }
}

# Only API Gateway can reach the internal load balancer.
resource "aws_security_group" "gateway" {
  count  = local.dashboard_count
  name   = "${local.dashboard_name}-gateway"
  vpc_id = data.aws_vpc.default.id
}

resource "aws_vpc_security_group_egress_rule" "gateway" {
  count                        = local.dashboard_count
  security_group_id            = aws_security_group.gateway[0].id
  referenced_security_group_id = aws_security_group.dashboard_lb[0].id
  ip_protocol                  = "tcp"
  from_port                    = 80
  to_port                      = 80
}

resource "aws_security_group" "dashboard_lb" {
  count  = local.dashboard_count
  name   = "${local.dashboard_name}-lb"
  vpc_id = data.aws_vpc.default.id

  ingress {
    protocol        = "tcp"
    from_port       = 80
    to_port         = 80
    security_groups = [aws_security_group.gateway[0].id]
  }
}

resource "aws_security_group" "dashboard" {
  count  = local.dashboard_count
  name   = local.dashboard_name
  vpc_id = data.aws_vpc.default.id

  ingress {
    protocol        = "tcp"
    from_port       = local.dashboard_port
    to_port         = local.dashboard_port
    security_groups = [aws_security_group.dashboard_lb[0].id]
  }

  # ECR, CloudWatch Logs and DynamoDB
  egress {
    protocol    = "tcp"
    from_port   = 443
    to_port     = 443
    cidr_blocks = ["0.0.0.0/0"]
  }
}

resource "aws_vpc_security_group_egress_rule" "dashboard_lb" {
  count                        = local.dashboard_count
  security_group_id            = aws_security_group.dashboard_lb[0].id
  referenced_security_group_id = aws_security_group.dashboard[0].id
  ip_protocol                  = "tcp"
  from_port                    = local.dashboard_port
  to_port                      = local.dashboard_port
}

resource "aws_lb" "dashboard" {
  internal           = true
  count              = local.dashboard_count
  name               = local.dashboard_name
  load_balancer_type = "application"
  security_groups    = [aws_security_group.dashboard_lb[0].id]
  subnets            = data.aws_subnets.default.ids

  lifecycle {
    precondition {
      condition     = length(data.aws_subnets.default.ids) >= 2
      error_message = "The dashboard load balancer needs default subnets in at least two availability zones."
    }
  }
}

resource "aws_lb_target_group" "dashboard" {
  count                = local.dashboard_count
  name                 = local.dashboard_name
  port                 = local.dashboard_port
  protocol             = "HTTP"
  target_type          = "ip"
  vpc_id               = data.aws_vpc.default.id
  deregistration_delay = 15

  health_check {
    path              = "/health"
    matcher           = "200"
    interval          = 15
    healthy_threshold = 2
  }
}

resource "aws_lb_listener" "dashboard" {
  count             = local.dashboard_count
  load_balancer_arn = aws_lb.dashboard[0].arn
  port              = 80
  protocol          = "HTTP"

  default_action {
    type             = "forward"
    target_group_arn = aws_lb_target_group.dashboard[0].arn
  }
}

resource "aws_cloudwatch_log_group" "dashboard" {
  count             = local.dashboard_count
  name              = "/ecs/${local.dashboard_name}"
  retention_in_days = 7
}

resource "aws_ecs_task_definition" "dashboard" {
  count                    = local.dashboard_count
  family                   = local.dashboard_name
  requires_compatibilities = ["FARGATE"]
  network_mode             = "awsvpc"
  cpu                      = "256"
  memory                   = local.replay_enabled ? "1024" : "512"
  execution_role_arn       = aws_iam_role.service["execution"].arn
  task_role_arn            = aws_iam_role.service["dashboard"].arn

  container_definitions = jsonencode(concat([{
    name         = "dashboard"
    image        = "${aws_ecr_repository.dashboard.repository_url}:${var.dashboard.image_tag}"
    essential    = true
    portMappings = [{ containerPort = local.dashboard_port, protocol = "tcp" }]
    environment = [
      { name = "RESULTS_BACKEND", value = "aws" },
      { name = "RESULTS_TABLE", value = aws_dynamodb_table.results.name },
      { name = "METRICS_PROJECT", value = var.project },
      { name = "REPLAY_ENABLED", value = tostring(local.replay_enabled) },
      { name = "AWS_REGION", value = var.region }
    ]
    logConfiguration = {
      logDriver = "awslogs"
      options = {
        awslogs-group         = aws_cloudwatch_log_group.dashboard[0].name
        awslogs-region        = var.region
        awslogs-stream-prefix = "dashboard"
      }
    }
  }], local.sender))
}

resource "aws_ecs_service" "dashboard" {
  count                             = local.dashboard_count
  name                              = local.dashboard_name
  cluster                           = aws_ecs_cluster.main.id
  task_definition                   = aws_ecs_task_definition.dashboard[0].arn
  desired_count                     = 1
  launch_type                       = "FARGATE"
  wait_for_steady_state             = true
  health_check_grace_period_seconds = 60
  depends_on                        = [aws_iam_role_policy.service, aws_iam_role_policy_attachment.replay, aws_iam_role_policy_attachment.metrics, aws_iam_role_policy_attachment.dashboard_logs, aws_lb_listener.dashboard, aws_vpc_security_group_egress_rule.dashboard_lb]

  deployment_circuit_breaker {
    enable   = true
    rollback = true
  }

  network_configuration {
    subnets          = data.aws_subnets.default.ids
    security_groups  = [aws_security_group.dashboard[0].id]
    assign_public_ip = true
  }

  load_balancer {
    target_group_arn = aws_lb_target_group.dashboard[0].arn
    container_name   = "dashboard"
    container_port   = local.dashboard_port
  }
}

output "dashboard_ecr_url" {
  value = aws_ecr_repository.dashboard.repository_url
}

# API Gateway VPC links support three London zones. Zone letters vary by account.
data "aws_subnets" "london_link" {
  count = var.region == "eu-west-2" ? local.dashboard_count : 0
  filter {
    name   = "subnet-id"
    values = data.aws_subnets.default.ids
  }
  filter {
    name   = "availability-zone-id"
    values = ["euw2-az1", "euw2-az2", "euw2-az3"]
  }
}

resource "aws_apigatewayv2_vpc_link" "dashboard" {
  count              = local.dashboard_count
  name               = local.dashboard_name
  subnet_ids         = var.region == "eu-west-2" ? data.aws_subnets.london_link[0].ids : data.aws_subnets.default.ids
  security_group_ids = [aws_security_group.gateway[0].id]
}

resource "aws_apigatewayv2_integration" "dashboard" {
  count              = local.dashboard_count
  api_id             = aws_apigatewayv2_api.records.id
  integration_type   = "HTTP_PROXY"
  integration_method = "GET"
  integration_uri    = aws_lb_listener.dashboard[0].arn
  connection_type    = "VPC_LINK"
  connection_id      = aws_apigatewayv2_vpc_link.dashboard[0].id
  request_parameters = { "overwrite:path" = "$request.path" }
}

resource "aws_apigatewayv2_route" "dashboard" {
  for_each           = local.dashboard_count == 1 ? toset(["GET /", "GET /{proxy+}"]) : toset([])
  api_id             = aws_apigatewayv2_api.records.id
  authorization_type = "AWS_IAM"
  route_key          = each.key
  target             = "integrations/${aws_apigatewayv2_integration.dashboard[0].id}"
}

output "dashboard_url" {
  description = "Private dashboard API. Requests must be signed with AWS credentials."
  value       = local.dashboard_count == 0 ? null : aws_apigatewayv2_api.records.api_endpoint
}
