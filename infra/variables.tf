# Set run_services in a local terraform.tfvars once the images are in ECR.

variable "region" {
  description = "Region of the AWS project."
  type        = string
  default     = "eu-west-2"
}

variable "run_services" {
  description = "Start the replay endpoint, workers and any configured dashboard for a test session."
  type        = bool
  default     = false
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
  validation {
    condition     = contains(["selected-features", "all-features"], var.model_version)
    error_message = "Choose selected-features or all-features to load the matching model."
  }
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
  validation {
    condition     = var.min_workers >= 1 && floor(var.min_workers) == var.min_workers
    error_message = "Backlog per worker needs at least one running task."
  }
}

variable "max_workers" {
  description = "Maximum worker count during a test. This does not limit total spending."
  type        = number
  default     = 2
  validation {
    condition     = var.max_workers >= 1 && floor(var.max_workers) == var.max_workers
    error_message = "The maximum worker count must be a positive whole number."
  }
}

variable "backlog_target" {
  description = "Autoscaling aims for this many waiting records per worker."
  type        = number
  default     = 100
  validation {
    condition     = var.backlog_target > 0
    error_message = "Choose a positive target for waiting records per running worker."
  }
}
