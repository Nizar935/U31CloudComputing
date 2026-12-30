# Printed after terraform apply (and any time with: terraform output)

output "records_endpoint" {
  description = "Signed replay endpoint for AwsTrafficReplay."
  value       = var.run_services ? "${aws_apigatewayv2_api.records.api_endpoint}/records" : null
}

output "queue_url" {
  description = "Give this to SendRecords (queue=...) to bypass the API when testing the workers."
  value       = aws_sqs_queue.records.url
}

output "dead_letter_queue_url" {
  value = aws_sqs_queue.dead_letter.url
}

output "ecr_url" {
  description = "docker push target for the worker image."
  value       = aws_ecr_repository.worker.repository_url
}

output "results_table" {
  description = "DynamoDB table the workers write to (Member 3's results-api reads it: RESULTS_TABLE)."
  value       = aws_dynamodb_table.results.name
}

output "model_bucket" {
  value = aws_s3_bucket.models.id
}

output "cluster_name" {
  value = aws_ecs_cluster.main.name
}

output "service_name" {
  value = one(aws_ecs_service.worker[*].name)
}
