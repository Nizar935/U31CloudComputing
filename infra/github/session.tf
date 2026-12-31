locals {
  london = "eu-west-2:${local.account}"
  iam    = "arn:aws:iam::${local.account}"
  state  = "arn:aws:s3:::ug31-london-state-26dec-hhf0k1gxq9"
  models = "arn:aws:s3:::ug31-models-${local.account}"
  api    = "arn:aws:apigateway:eu-west-2::"
  ec2    = "arn:aws:ec2:${local.london}"
  ecs    = "arn:aws:ecs:${local.london}"
  lb     = "arn:aws:elasticloadbalancing:${local.london}"
  project_tag = {
    StringEquals = { "aws:ResourceTag/Project" = "UG-31 Cloud-IDS" }
  }
  requested_tag = {
    StringEquals = { "aws:RequestTag/Project" = "UG-31 Cloud-IDS" }
  }
}

resource "aws_iam_role_policy" "session" {
  name = "ug31-london"
  role = aws_iam_role.deploy.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect    = "Allow"
        Action    = ["s3:ListBucket"]
        Resource  = local.state
        Condition = { StringLike = { "s3:prefix" = ["env:/*", "london/ug31.tfstate*"] } }
      },
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:PutObject"]
        Resource = ["${local.state}/london/ug31.tfstate", "${local.state}/london/ug31.tfstate.tflock"]
      },
      {
        Effect   = "Allow"
        Action   = "s3:DeleteObject"
        Resource = "${local.state}/london/ug31.tfstate.tflock"
      },
      {
        Effect   = "Allow"
        Action   = ["s3:GetBucket*", "s3:GetLifecycleConfiguration", "s3:GetReplicationConfiguration", "s3:GetAccelerateConfiguration", "s3:GetEncryptionConfiguration", "s3:ListBucket"]
        Resource = local.models
      },
      {
        Effect   = "Allow"
        Action   = ["s3:GetObject", "s3:GetObjectTagging", "s3:GetObjectAttributes"]
        Resource = [for prefix in ["models", "releases/lambda", "datasets/seed42-v1"] : "${local.models}/${prefix}/*"]
      },
      {
        Effect   = "Allow"
        Action   = ["iam:GetRole", "iam:GetRolePolicy", "iam:ListRolePolicies", "iam:ListAttachedRolePolicies", "iam:ListInstanceProfilesForRole", "iam:GetPolicy", "iam:GetPolicyVersion"]
        Resource = ["${local.iam}:role/ug31-*", "${local.iam}:policy/ug31-*"]
      },
      {
        Effect    = "Allow"
        Action    = ["iam:AttachRolePolicy", "iam:DetachRolePolicy"]
        Resource  = "${local.iam}:role/ug31-dashboard"
        Condition = { ArnEquals = { "iam:PolicyARN" = ["${local.iam}:policy/ug31-worker-metrics", "${local.iam}:policy/ug31-replay"] } }
      },
      {
        Effect    = "Allow"
        Action    = ["iam:AttachRolePolicy", "iam:DetachRolePolicy"]
        Resource  = "${local.iam}:role/ug31-execution"
        Condition = { ArnEquals = { "iam:PolicyARN" = "${local.iam}:policy/ug31-dashboard-logs" } }
      },
      {
        Effect   = "Allow"
        Action   = ["iam:CreateRole", "iam:DeleteRole", "iam:TagRole"]
        Resource = "${local.iam}:role/ug31-browser"
      },
      {
        Effect    = "Allow"
        Action    = "iam:PassRole"
        Resource  = "${local.iam}:role/ug31-browser"
        Condition = { StringEquals = { "iam:PassedToService" = "lambda.amazonaws.com" } }
      },
      {
        Effect    = "Allow"
        Action    = "iam:PassRole"
        Resource  = [for name in ["worker", "execution", "dashboard"] : "${local.iam}:role/ug31-${name}"]
        Condition = { StringEquals = { "iam:PassedToService" = "ecs-tasks.amazonaws.com" } }
      },
      {
        Effect   = "Allow"
        Action   = ["ssm:PutParameter", "ssm:GetParameters", "ssm:DeleteParameter"]
        Resource = [for name in ["access", "login"] : "arn:aws:ssm:${local.london}:parameter/ug31/dashboard/${name}"]
      },
      {
        Effect   = "Allow"
        Action   = ["dynamodb:DescribeTable", "dynamodb:DescribeContinuousBackups", "dynamodb:DescribeTimeToLive", "dynamodb:ListTagsOfResource"]
        Resource = "arn:aws:dynamodb:${local.london}:table/ug31-results"
      },
      {
        Effect   = "Allow"
        Action   = ["sqs:GetQueueAttributes", "sqs:ListQueueTags"]
        Resource = "arn:aws:sqs:${local.london}:ug31-records*"
      },
      {
        Effect   = "Allow"
        Action   = ["ecr:DescribeImages", "ecr:DescribeRepositories", "ecr:GetLifecyclePolicy", "ecr:ListTagsForResource"]
        Resource = "arn:aws:ecr:${local.london}:repository/ug31-*"
      },
      {
        Effect   = "Allow"
        Action   = ["lambda:GetFunction", "lambda:GetFunctionCodeSigningConfig", "lambda:GetFunctionConfiguration", "lambda:GetPolicy", "lambda:ListVersionsByFunction", "lambda:ListTags"]
        Resource = "arn:aws:lambda:${local.london}:function:ug31-*"
      },
      {
        Effect   = "Allow"
        Action   = ["lambda:CreateFunction", "lambda:DeleteFunction", "lambda:TagResource", "lambda:AddPermission", "lambda:RemovePermission"]
        Resource = "arn:aws:lambda:${local.london}:function:ug31-browser"
      },
      {
        Effect   = "Allow"
        Action   = ["logs:CreateLogGroup", "logs:DeleteLogGroup", "logs:PutRetentionPolicy", "logs:TagResource", "logs:TagLogGroup"]
        Resource = "arn:aws:logs:${local.london}:log-group:/ecs/ug31-dashboard*"
      },
      {
        Effect   = "Allow"
        Action   = ["ecs:CreateService", "ecs:UpdateService", "ecs:DeleteService", "ecs:TagResource", "ecs:DeregisterTaskDefinition"]
        Resource = ["${local.ecs}:service/ug31-cluster/ug31-worker", "${local.ecs}:service/ug31-cluster/ug31-dashboard", "${local.ecs}:task-definition/ug31-worker:*", "${local.ecs}:task-definition/ug31-dashboard:*"]
      },
      {
        Effect    = "Allow"
        Action    = ["ecs:RegisterTaskDefinition"]
        Resource  = "*"
        Condition = local.requested_tag
      },
      {
        Effect    = "Allow"
        Action    = ["application-autoscaling:RegisterScalableTarget", "application-autoscaling:DeregisterScalableTarget", "application-autoscaling:PutScalingPolicy", "application-autoscaling:DeleteScalingPolicy"]
        Resource  = "arn:aws:application-autoscaling:${local.london}:scalable-target/*"
        Condition = { StringEquals = { "application-autoscaling:service-namespace" = "ecs" } }
      },
      {
        Effect    = "Allow"
        Action    = ["ec2:CreateSecurityGroup", "ec2:CreateTags"]
        Resource  = ["${local.ec2}:security-group/*", "${local.ec2}:security-group-rule/*"]
        Condition = local.requested_tag
      },
      {
        Effect   = "Allow"
        Action   = ["ec2:CreateSecurityGroup"]
        Resource = "${local.ec2}:vpc/*"
      },
      {
        Effect    = "Allow"
        Action    = ["ec2:DeleteSecurityGroup", "ec2:AuthorizeSecurityGroupIngress", "ec2:RevokeSecurityGroupIngress", "ec2:AuthorizeSecurityGroupEgress", "ec2:RevokeSecurityGroupEgress"]
        Resource  = "${local.ec2}:security-group/*"
        Condition = local.project_tag
      },
      {
        Effect   = "Allow"
        Action   = ["ec2:AuthorizeSecurityGroupEgress", "ec2:AuthorizeSecurityGroupIngress"]
        Resource = "${local.ec2}:security-group-rule/*"
      },
      {
        Effect   = "Allow"
        Action   = ["elasticloadbalancing:CreateLoadBalancer", "elasticloadbalancing:CreateTargetGroup", "elasticloadbalancing:CreateListener", "elasticloadbalancing:DeleteLoadBalancer", "elasticloadbalancing:DeleteTargetGroup", "elasticloadbalancing:DeleteListener", "elasticloadbalancing:AddTags", "elasticloadbalancing:ModifyLoadBalancerAttributes", "elasticloadbalancing:ModifyTargetGroupAttributes"]
        Resource = [for path in ["loadbalancer/app", "listener/app", "targetgroup"] : "${local.lb}:${path}/ug31-dashboard/*"]
      },
      {
        Effect    = "Allow"
        Action    = ["apigateway:POST"]
        Resource  = ["${local.api}/apis", "${local.api}/vpclinks"]
        Condition = local.requested_tag
      },
      {
        Effect    = "Allow"
        Action    = ["apigateway:DELETE"]
        Resource  = ["${local.api}/vpclinks/*"]
        Condition = local.project_tag
      },
      {
        Effect    = "Allow"
        Action    = "application-autoscaling:TagResource"
        Resource  = "arn:aws:application-autoscaling:${local.london}:scalable-target/*"
        Condition = local.requested_tag
      },
      {
        Effect    = "Allow"
        Action    = "apigateway:DELETE"
        Resource  = "${local.api}/apis/*"
        Condition = { StringEquals = { "apigateway:Resource/ApiName" = "ug31-browser" } }
      },
      {
        Effect   = "Allow"
        Action   = ["apigateway:POST", "apigateway:DELETE", "apigateway:PATCH"]
        Resource = [for path in ["apis/*/routes*", "apis/*/integrations*", "apis/*/authorizers*", "apis/*/stages*"] : "${local.api}/${path}"]
      },
      {
        Effect    = "Allow"
        Action    = ["ec2:DescribeVpcs", "ec2:DescribeVpcAttribute", "ec2:DescribeSubnets", "ec2:DescribeNetworkInterfaces", "ec2:DescribeSecurityGroups", "ec2:DescribeSecurityGroupRules", "ec2:DescribeTags", "ec2:DescribeAvailabilityZones", "elasticloadbalancing:Describe*", "apigateway:GET", "application-autoscaling:Describe*", "application-autoscaling:ListTagsForResource", "ecs:DescribeClusters", "ecs:DescribeServices", "ecs:DescribeTaskDefinition", "ecs:ListTagsForResource", "logs:DescribeLogGroups", "logs:ListTagsForResource", "logs:ListTagsLogGroup"]
        Resource  = "*"
        Condition = { StringEquals = { "aws:RequestedRegion" = "eu-west-2" } }
      }
    ]
  })
}
