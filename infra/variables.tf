variable "region" {
  type    = string
  default = "us-east-1"
}

variable "alert_email" {
  description = "Receives the budget alert, and is the administrator's login. Its password is the SSM parameter /order-service/ADMIN_PASSWORD"
  type        = string
}

variable "public_demo" {
  description = "true starts the demo profile: sample data, plus logins and a payment signer anyone can use. Never for real customers"
  type        = bool
  default     = false
}

variable "monthly_budget_usd" {
  type    = string
  default = "50"
}

variable "github_repository" {
  description = "The only repository allowed to deploy"
  type        = string
  default     = "cezarnovaes/order-service"
}

variable "secrets_version" {
  description = "Increase to rotate every password and key. The running application keeps the old ones, so deploy right after"
  type        = number
  default     = 1
}

variable "create_github_oidc_provider" {
  description = "false if the AWS account already trusts GitHub Actions"
  type        = bool
  default     = true
}
