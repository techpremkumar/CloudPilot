# Phase 2: cost guardrail only. Run `terraform plan` and review before applying.
terraform {
  required_version = ">= 1.6"
  required_providers {
    aws = {
      source  = "hashicorp/aws"
      version = "~> 5.0"
    }
  }
}

variable "region" {
  default = "ap-south-1"
}

variable "alert_email" {
  type = string
}

variable "budget_usd" {
  default = "1"
}

provider "aws" {
  region = var.region
}

resource "aws_budgets_budget" "monthly" {
  name         = "cloudpilot-monthly"
  budget_type  = "COST"
  limit_amount = var.budget_usd
  limit_unit   = "USD"
  time_unit    = "MONTHLY"

  notification {
    comparison_operator        = "GREATER_THAN"
    threshold                  = 80
    threshold_type             = "PERCENTAGE"
    notification_type          = "ACTUAL"
    subscriber_email_addresses = [var.alert_email]
  }
}
