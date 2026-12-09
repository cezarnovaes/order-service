variable "region" {
  type    = string
  default = "us-east-1"
}

variable "alert_email" {
  description = "Receives the budget alert"
  type        = string
}

variable "monthly_budget_usd" {
  type    = string
  default = "40"
}

variable "github_repository" {
  description = "The only repository allowed to deploy"
  type        = string
  default     = "cezarnovaes/order-service"
}

variable "secrets_version" {
  description = "Increase to rotate every password and key"
  type        = number
  default     = 1
}
