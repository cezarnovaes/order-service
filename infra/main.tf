# A small, cheap environment: one EC2 instance (application + Kafka), RDS for PostgreSQL, CloudFront for HTTPS.
# No NAT gateway, load balancer or MSK: they would multiply the price.

terraform {
  required_version = ">= 1.11" # write-only arguments keep the passwords out of the state file
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 6.0"
    }
    random = {
      source  = "hashicorp/random"
      version = "~> 3.7"
    }
    github = {
      source  = "integrations/github"
      version = "~> 6.13"
    }
  }
}

provider "aws" {
  region = var.region
  default_tags {
    tags = { Project = local.name, ManagedBy = "terraform" }
  }
}

locals {
  name = "order-service"
}

data "aws_caller_identity" "current" {}

data "aws_availability_zones" "available" {
  state = "available"
}

# Warns by e-mail before a forgotten environment becomes an expensive one
resource "aws_budgets_budget" "monthly" {
  name         = local.name
  budget_type  = "COST"
  limit_amount = var.monthly_budget_usd
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  notification {
    comparison_operator        = "GREATER_THAN"
    notification_type          = "FORECASTED"
    threshold                  = 80
    threshold_type             = "PERCENTAGE"
    subscriber_email_addresses = [var.alert_email]
  }
}
