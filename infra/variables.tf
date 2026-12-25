# Settings you might change. Override any of them with -var, e.g. terraform apply -var max_workers=8

variable "region" {
  description = "AWS Academy Learner Lab only allows us-east-1 and us-west-2."
  type        = string
  default     = "us-east-1"
}

variable "project" {
  description = "Prefix for every resource name."
  type        = string
  default     = "ug31"
}

variable "image_tag" {
  description = "Which worker image tag in ECR to run. GitHub Actions pushes 'latest' and the commit id."
  type        = string
  default     = "latest"
}

variable "model_version" {
  description = "Label stored with every result, e.g. selected-features or all-features."
  type        = string
  default     = "selected-features"
}

variable "worker_cpu" {
  description = "Fargate CPU units per worker (1024 = 1 vCPU)."
  type        = number
  default     = 512
}

variable "worker_memory" {
  description = "Fargate memory per worker in MB."
  type        = number
  default     = 1024
}

variable "min_workers" {
  description = "Workers kept running even when the queue is empty."
  type        = number
  default     = 1
}

variable "max_workers" {
  description = "Upper limit for autoscaling. This is the cost cap."
  type        = number
  default     = 5
}

variable "backlog_target" {
  description = "Autoscaling aims for this many waiting records per worker."
  type        = number
  default     = 100
}
