# Set only while building the images. The repositories outlive this project.
variable "build_tag" {
  type        = string
  default     = null
  description = "Git commit ID, or candidate- followed by the SHA-256 of a test archive."
  validation {
    condition     = var.build_tag == null ? true : can(regex("^([0-9a-f]{40}|candidate-[0-9a-f]{64})$", var.build_tag))
    error_message = "Use a full commit ID or a candidate archive tag."
  }
}

locals {
  build_name    = "${var.project}-images"
  build_count   = var.build_tag == null ? 0 : 1
  build_archive = "${path.module}/.terraform/${coalesce(var.build_tag, "off")}.zip"
}

resource "aws_s3_object" "build" {
  count       = local.build_count
  bucket      = aws_s3_bucket.models.id
  key         = "build/${var.build_tag}.zip"
  source      = local.build_archive
  source_hash = filesha256(local.build_archive)
  depends_on  = [aws_s3_bucket_public_access_block.models]

  lifecycle {
    precondition {
      condition     = !startswith(var.build_tag, "candidate-") || var.build_tag == "candidate-${filesha256(local.build_archive)}"
      error_message = "The candidate tag must match the archive contents."
    }
  }
}

resource "aws_cloudwatch_log_group" "build" {
  count             = local.build_count
  name              = "/aws/codebuild/${local.build_name}"
  retention_in_days = 1
}

resource "aws_iam_role" "build" {
  count = local.build_count
  name  = local.build_name
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRole"
      Principal = { Service = "codebuild.amazonaws.com" }
      Condition = {
        StringEquals = {
          "aws:SourceAccount" = local.account_id
          "aws:SourceArn"     = "arn:aws:codebuild:${var.region}:${local.account_id}:project/${local.build_name}"
        }
      }
    }]
  })
}

resource "aws_iam_role_policy" "build" {
  count = local.build_count
  name  = local.build_name
  role  = aws_iam_role.build[0].id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect   = "Allow"
        Action   = ["s3:GetBucketLocation", "s3:GetBucketAcl"]
        Resource = aws_s3_bucket.models.arn
      },
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:GetObjectVersion"]
        Resource = "${aws_s3_bucket.models.arn}/${aws_s3_object.build[0].key}"
      },
      {
        Effect   = "Allow"
        Action   = ["logs:CreateLogStream", "logs:PutLogEvents"]
        Resource = "${aws_cloudwatch_log_group.build[0].arn}:*"
      },
      {
        Effect   = "Allow"
        Action   = ["ecr:GetAuthorizationToken"]
        Resource = "*"
      },
      {
        Effect = "Allow"
        Action = [
          "ecr:BatchCheckLayerAvailability", "ecr:InitiateLayerUpload", "ecr:UploadLayerPart",
          "ecr:CompleteLayerUpload", "ecr:PutImage", "ecr:BatchGetImage", "ecr:GetDownloadUrlForLayer"
        ]
        Resource = [aws_ecr_repository.worker.arn, aws_ecr_repository.dashboard.arn]
      }
    ]
  })
}

resource "aws_codebuild_project" "images" {
  count                  = local.build_count
  name                   = local.build_name
  service_role           = aws_iam_role.build[0].arn
  build_timeout          = 15
  queued_timeout         = 10
  concurrent_build_limit = 1
  depends_on             = [aws_iam_role_policy.build]

  artifacts {
    type = "NO_ARTIFACTS"
  }
  logs_config {
    cloudwatch_logs {
      group_name = aws_cloudwatch_log_group.build[0].name
    }
  }
  source {
    type      = "S3"
    location  = "${aws_s3_bucket.models.id}/${aws_s3_object.build[0].key}"
    buildspec = file("${path.module}/images.yml")
  }
  environment {
    compute_type    = "BUILD_GENERAL1_SMALL"
    image           = "aws/codebuild/standard:7.0"
    type            = "LINUX_CONTAINER"
    privileged_mode = true

    environment_variable {
      name  = "WORKER"
      value = aws_ecr_repository.worker.repository_url
    }
    environment_variable {
      name  = "DASHBOARD"
      value = aws_ecr_repository.dashboard.repository_url
    }
    environment_variable {
      name  = "TAG"
      value = var.build_tag
    }
  }
}
