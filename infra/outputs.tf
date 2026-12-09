output "url" {
  value = "https://${aws_cloudfront_distribution.main.domain_name}"
}

# The three repository variables the deploy workflow needs
output "AWS_ROLE_ARN" {
  value = aws_iam_role.deploy.arn
}

output "AWS_REGION" {
  value = var.region
}

output "AWS_INSTANCE_ID" {
  value = aws_instance.app.id
}
