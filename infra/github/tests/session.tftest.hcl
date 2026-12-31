mock_provider "aws" {
  mock_data "aws_caller_identity" {
    defaults = { account_id = "123456789012" }
  }
  mock_resource "aws_iam_openid_connect_provider" {
    override_during = plan
    defaults = {
      arn = "arn:aws:iam::123456789012:oidc-provider/token.actions.githubusercontent.com"
    }
  }
}

run "london_access" {
  command = plan

  assert {
    condition = alltrue([
      for claim, value in {
        aud              = "sts.amazonaws.com"
        ref              = "refs/heads/main"
        repository_id    = "1447484756"
        job_workflow_ref = "Nizar935/U31CloudComputing/.github/workflows/session.yml@refs/heads/main"
      } : jsondecode(aws_iam_role.deploy.assume_role_policy).Statement[0].Condition.StringEquals["token.actions.githubusercontent.com:${claim}"] == value
    ])
    error_message = "Only the London session workflow on main should be trusted."
  }

  assert {
    condition = (
      toset(jsondecode(aws_iam_role.deploy.assume_role_policy).Statement[0].Condition.StringEquals["token.actions.githubusercontent.com:actor_id"]) == toset(["183302243", "183370053", "182931280"]) &&
      alltrue([for subject in jsondecode(aws_iam_role.deploy.assume_role_policy).Statement[0].Condition.StringEquals["token.actions.githubusercontent.com:sub"] : endswith(subject, ":environment:ug31-london") && !strcontains(subject, "*")])
    )
    error_message = "Keep deployment access limited to the three team members and the London environment."
  }

  assert {
    condition = (
      length(aws_iam_role_policy.session.policy) <= 10240 &&
      !can(regex("(?i)iam:(PutRolePolicy|CreatePolicy|UpdateAssumeRolePolicy|\\*)|sqs:PurgeQueue|dynamodb:DeleteTable|london/github.tfstate", aws_iam_role_policy.session.policy))
    )
    error_message = "A session cannot rewrite IAM policies, purge traffic, delete results or manage its own state."
  }
}
