# GitHub proves who it is with a short-lived token; AWS trusts it only for deploy.yml on main, in this repository's
# "demo" environment, and only to run deploy.sh with an image digest on this one instance.

# An account can have only one, so if yours has it already: -var create_github_oidc_provider=false
resource "aws_iam_openid_connect_provider" "github" {
  count          = var.create_github_oidc_provider ? 1 : 0
  url            = "https://token.actions.githubusercontent.com"
  client_id_list = ["sts.amazonaws.com"]
}

data "aws_iam_openid_connect_provider" "github" {
  count = var.create_github_oidc_provider ? 0 : 1
  url   = "https://token.actions.githubusercontent.com"
}

resource "aws_iam_role" "deploy" {
  name = "${local.name}-deploy"
  assume_role_policy = jsonencode({
    Version = "2012-10-17"
    Statement = [{
      Effect    = "Allow"
      Action    = "sts:AssumeRoleWithWebIdentity"
      Principal = { Federated = one(concat(aws_iam_openid_connect_provider.github[*].arn, data.aws_iam_openid_connect_provider.github[*].arn)) }
      Condition = {
        StringEquals = {
          "token.actions.githubusercontent.com:aud" = "sts.amazonaws.com"
          # The format set in github.tf: this repository, the demo environment, and deploy.yml as it is on main
          "token.actions.githubusercontent.com:sub" = join(":", [
            "repo", var.github_repository,
            "environment", "demo",
            "job_workflow_ref", "${var.github_repository}/.github/workflows/deploy.yml@refs/heads/main"
          ])
        }
      }
    }]
  })
}

resource "aws_iam_role_policy" "deploy" {
  role = aws_iam_role.deploy.id
  policy = jsonencode({
    Version = "2012-10-17"
    Statement = [
      {
        Effect = "Allow"
        Action = "ssm:SendCommand"
        Resource = [
          aws_instance.app.arn,
          aws_ssm_document.deploy.arn
        ]
      },
      {
        Effect   = "Allow"
        Action   = "ssm:GetCommandInvocation"
        Resource = "*"
      }
    ]
  })
}

# AWS-RunShellScript would let the deploy role run anything as root, including reading every secret.
# This document runs one script (deploy.sh, written into it), and only with a value that looks like an image digest.
resource "aws_ssm_document" "deploy" {
  name            = "${local.name}-deploy"
  document_type   = "Command"
  document_format = "YAML"
  content = yamlencode({
    schemaVersion = "2.2"
    description   = "Deploys one image of the application, identified by its digest"
    parameters = {
      digest = {
        type           = "String"
        allowedPattern = "^sha256:[0-9a-f]{64}$"
      }
    }
    mainSteps = [{
      action = "aws:runShellScript"
      name   = "deploy"
      # The script travels in the document: change a setting, apply, and the next deploy uses it
      inputs = { runCommand = split("\n", templatefile("${path.module}/deploy.sh", {
        name        = local.name
        region      = var.region
        repository  = var.github_repository
        db_host     = aws_db_instance.main.address
        admin_email = var.alert_email
        public_demo = var.public_demo
      })) }
    }]
  })
}
