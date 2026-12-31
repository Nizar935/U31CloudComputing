# terraform test uses a simulated AWS provider. Build the ingestion jar first.
mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = { account_id = "123456789012" }
  }
  mock_data "aws_subnets" {
    defaults = { ids = ["subnet-0123456789abcdef0", "subnet-1123456789abcdef0"] }
  }
}

run "idle" {
  command = plan
  assert {
    condition     = length(aws_ecs_service.fitness) == 0 && length(aws_iam_role.fitness) == 0 && length(aws_iam_role_policy_attachment.metrics) == 0 && length(aws_iam_role_policy_attachment.dashboard_logs) == 0 && length(aws_iam_role_policy_attachment.replay) == 0
    error_message = "No dashboard metric access outside a session."
  }
  assert {
    condition     = length(aws_appautoscaling_policy.backlog_per_worker) == 0
    error_message = "An idle deployment should have no scaling policy."
  }
  assert {
    condition     = var.region == "eu-west-2" && length(aws_ecs_service.worker) == 0 && length(aws_lb.dashboard) == 0 && length(aws_apigatewayv2_route.post_records) == 0 && length(aws_appautoscaling_target.worker) == 0
    error_message = "Workers, dashboard and the replay endpoint should be off until requested."
  }
  assert {
    condition     = length(aws_s3_object.model) == 2 && aws_s3_object.model[var.model_version].key == "models/ids-model.bin" && aws_s3_bucket_public_access_block.models.block_public_policy
    error_message = "Store both models privately and start with the selected features."
  }
  assert {
    condition     = length(aws_codebuild_project.images) == 0 && length(aws_s3_object.build) == 0 && length(aws_iam_role.build) == 0 && length(aws_iam_role_policy.build) == 0 && length(aws_cloudwatch_log_group.build) == 0
    error_message = "The temporary builder and its source should be gone after a build."
  }
}

run "session" {
  command = plan
  assert {
    condition     = length(aws_iam_role_policy_attachment.metrics) == 1 && length(aws_iam_role_policy_attachment.dashboard_logs) == 1
    error_message = "A running dashboard must be able to read worker metrics."
  }
  override_data {
    target = data.aws_subnets.london_link
    values = { ids = ["subnet-0123456789abcdef0"] }
  }
  variables {
    run_services  = true
    dashboard     = { image_tag = "test1234" }
    model_version = "all-features"
  }
  assert {
    condition     = length(aws_apigatewayv2_api.browser) == 0 && length(aws_lambda_function.browser) == 0 && output.browser_login == null
    error_message = "Starting a dashboard alone must keep browser sign-in disabled."
  }
  assert {
    condition     = length(aws_apigatewayv2_route.replay) == 0 && length(aws_iam_role_policy_attachment.replay) == 0 && length(local.sender) == 0
    error_message = "Replay needs an explicit browser session. Do not upload data or grant sending permissions by default."
  }
  assert {
    condition     = toset(aws_apigatewayv2_vpc_link.dashboard[0].subnet_ids) == toset(["subnet-0123456789abcdef0"]) && length(aws_lb.dashboard[0].subnets) == 2
    error_message = "Only the API Gateway link should use the filtered London subnets."
  }
  assert {
    condition     = aws_apigatewayv2_route.post_records[0].authorization_type == "AWS_IAM" && aws_lb.dashboard[0].internal && length(aws_apigatewayv2_route.dashboard) == 2 && alltrue([for route in aws_apigatewayv2_route.dashboard : route.authorization_type == "AWS_IAM"])
    error_message = "Dashboard and ingestion must require authenticated requests."
  }
  assert {
    condition     = aws_lb_target_group.dashboard[0].health_check[0].path == "/health" && aws_ecs_service.dashboard[0].desired_count == 1 && aws_appautoscaling_target.worker[0].max_capacity == 2 && aws_s3_object.model[var.model_version].key == "models/ids-model-all.bin"
    error_message = "Check the dashboard health check, task count and model selection."
  }
  assert {
    condition     = length(aws_iam_role.service) == 4 && !contains(local.policies.dashboard[0].Action, "dynamodb:PutItem")
    error_message = "The dashboard needs its own read-only role."
  }
}

run "reject_plaintext_browser_code" {
  command = plan
  variables {
    browser_access = { code_sha256 = "invalid", expires_at = "2027-01-01T12:00:00Z" }
  }
  expect_failures = [var.browser_access]
}

run "worker_only" {
  command = plan
  variables {
    run_services = true
  }
  assert {
    condition     = aws_appautoscaling_policy.backlog_per_worker[0].target_tracking_scaling_policy_configuration[0].target_value == 100
    error_message = "The short load test must not change the usual backlog target."
  }
  assert {
    condition     = length(aws_ecs_service.worker) == 1 && length(aws_ecs_service.dashboard) == 0 && length(aws_apigatewayv2_vpc_link.dashboard) == 0
    error_message = "The worker can run without the dashboard."
  }
}

run "single_worker_comparison" {
  command = plan
  variables {
    run_services = true
    min_workers  = 1
    max_workers  = 1
    worker_cpu   = 512
  }
  assert {
    condition = (
      aws_ecs_service.worker[0].desired_count == 1 &&
      aws_appautoscaling_target.worker[0].min_capacity == 1 &&
      aws_appautoscaling_target.worker[0].max_capacity == 1 &&
      tonumber(aws_ecs_task_definition.worker.cpu) == 512
    )
    error_message = "Both models must use the same single half-vCPU worker."
  }
}

run "scaling_test" {
  command = plan
  variables {
    run_services   = true
    worker_cpu     = 256
    backlog_target = 5
  }
  assert {
    condition = (
      aws_ecs_service.worker[0].desired_count == 1 &&
      aws_appautoscaling_target.worker[0].min_capacity == 1 &&
      aws_appautoscaling_target.worker[0].max_capacity == 2 &&
      tonumber(aws_ecs_task_definition.worker.cpu) == 256 &&
      aws_appautoscaling_target.worker[0].scalable_dimension == "ecs:service:DesiredCount" &&
      aws_appautoscaling_policy.backlog_per_worker[0].policy_type == "TargetTrackingScaling" &&
      aws_appautoscaling_policy.backlog_per_worker[0].target_tracking_scaling_policy_configuration[0].target_value == 5 &&
      !aws_appautoscaling_policy.backlog_per_worker[0].target_tracking_scaling_policy_configuration[0].disable_scale_in
    )
    error_message = "Start with one worker and allow target tracking to scale both ways between one and two."
  }
  assert {
    condition = toset([
      for m in aws_appautoscaling_policy.backlog_per_worker[0].target_tracking_scaling_policy_configuration[0].customized_metric_specification[0].metrics : m.id
      ]) == toset(["m1", "m2", "e1"]) && alltrue([
      for m in aws_appautoscaling_policy.backlog_per_worker[0].target_tracking_scaling_policy_configuration[0].customized_metric_specification[0].metrics :
      m.id == "e1" ? (m.return_data && m.expression == "m1 / m2") : (
        !m.return_data && (
          m.id == "m1" ? m.metric_stat[0].metric[0].metric_name == "ApproximateNumberOfMessagesVisible" :
          m.id == "m2" && m.metric_stat[0].metric[0].metric_name == "RunningTaskCount"
        )
      )
    ])
    error_message = "Scale on the number of visible SQS records divided by the running worker count."
  }
}

run "reject_fractional_worker_count" {
  command = plan
  variables {
    max_workers = 1.5
  }
  expect_failures = [var.max_workers]
}

run "reject_zero_backlog_target" {
  command = plan
  variables {
    backlog_target = 0
  }
  expect_failures = [var.backlog_target]
}

run "reject_unknown_model" {
  command = plan
  variables {
    model_version = "unknown"
  }
  expect_failures = [var.model_version]
}

run "reject_unversioned_build" {
  command = plan
  variables {
    build_tag = "latest"
  }
  expect_failures = [var.build_tag]
}

run "reject_invalid_scale" {
  command = plan
  variables {
    run_services = true
    min_workers  = 3
    max_workers  = 2
  }
  expect_failures = [aws_appautoscaling_target.worker]
}

run "fitness_workers_only" {
  command = plan
  variables {
    goaga_enabled = true
    goaga_workers = 4
    image_tag     = "merged-test"
  }
  assert {
    condition     = aws_ecs_service.fitness[0].desired_count == 4 && length(aws_ecs_service.worker) == 0 && length(aws_lb.dashboard) == 0 && length(aws_iam_role.fitness) == 1 && length(local.sender) == 0
    error_message = "A feature search should run independently from live detection."
  }
}

run "reject_fractional_fitness_workers" {
  command = plan
  variables {
    goaga_workers = 1.5
  }
  expect_failures = [var.goaga_workers]
}
