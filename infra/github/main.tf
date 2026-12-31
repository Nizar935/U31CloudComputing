# Run once as the project owner. Session jobs only use the application state.
terraform {
  required_version = ">= 1.10"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.0"
    }
  }
  backend "s3" {
    bucket       = "ug31-london-state-26dec-hhf0k1gxq9"
    key          = "london/github.tfstate"
    region       = "eu-west-2"
    encrypt      = true
    use_lockfile = true
  }
}

provider "aws" {
  region = "eu-west-2"
}

data "aws_caller_identity" "owner" {}

locals {
  account = data.aws_caller_identity.owner.account_id
  repo    = "Nizar935/U31CloudComputing"
  issuer  = "token.actions.githubusercontent.com"
  team = {
    Sohaibgee      = "183302243"
    MuhammedAli392 = "183370053"
    Nizar935       = "182931280"
  }
}

resource "aws_iam_openid_connect_provider" "github" {
  url            = "https://${local.issuer}"
  client_id_list = ["sts.amazonaws.com"]
}

resource "aws_iam_role" "deploy" {
  name = "ug31-github"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Principal = { Federated = aws_iam_openid_connect_provider.github.arn }
      Action    = "sts:AssumeRoleWithWebIdentity"
      Condition = {
        StringEquals = {
          "${local.issuer}:aud"                 = "sts.amazonaws.com"
          "${local.issuer}:repository_id"       = "1447484756"
          "${local.issuer}:repository_owner_id" = local.team.Nizar935
          "${local.issuer}:ref"                 = "refs/heads/main"
          "${local.issuer}:job_workflow_ref"    = "${local.repo}/.github/workflows/session.yml@refs/heads/main"
          "${local.issuer}:actor_id"            = values(local.team)
          "${local.issuer}:sub" = [
            "repo:${local.repo}:environment:ug31-london",
            "repo:Nizar935@182931280/U31CloudComputing@1447484756:environment:ug31-london"
          ]
        }
      }
    }]
  })
}

output "deploy_role_arn" {
  value = aws_iam_role.deploy.arn
}
