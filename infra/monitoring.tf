# The local Prometheus and its alerts do not exist here, so AWS watches the two things that matter most:
# is the machine healthy, and does the shop answer from the outside. Both send an e-mail to alert_email
# (AWS asks once to confirm the subscription).

resource "aws_sns_topic" "alerts" {
  name = "${local.name}-alerts"
}

resource "aws_sns_topic_subscription" "alerts" {
  topic_arn = aws_sns_topic.alerts.arn
  protocol  = "email"
  endpoint  = var.alert_email
}

# A failure of AWS's own hardware: the instance is moved to another host, with the same address and disk
resource "aws_cloudwatch_metric_alarm" "host_failed" {
  alarm_name          = "${local.name}-host-failed"
  namespace           = "AWS/EC2"
  metric_name         = "StatusCheckFailed_System"
  dimensions          = { InstanceId = aws_instance.app.id }
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 2
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  alarm_actions       = ["arn:aws:automate:${var.region}:ec2:recover", aws_sns_topic.alerts.arn]
}

# The operating system stopped answering (out of memory, full disk): restarted, and someone is told
resource "aws_cloudwatch_metric_alarm" "instance_failed" {
  alarm_name          = "${local.name}-instance-failed"
  namespace           = "AWS/EC2"
  metric_name         = "StatusCheckFailed_Instance"
  dimensions          = { InstanceId = aws_instance.app.id }
  statistic           = "Maximum"
  period              = 60
  evaluation_periods  = 3
  threshold           = 1
  comparison_operator = "GreaterThanOrEqualToThreshold"
  alarm_actions       = ["arn:aws:automate:${var.region}:ec2:reboot", aws_sns_topic.alerts.arn]
}

# A healthy machine can still serve errors: checkers in several places ask for the catalog through CloudFront,
# the way a customer would. Health check metrics only exist in us-east-1, so the alarm and its topic live there.
provider "aws" {
  alias  = "us_east_1"
  region = "us-east-1"
  default_tags {
    tags = { Project = local.name, ManagedBy = "terraform" }
  }
}

resource "aws_route53_health_check" "shop" {
  fqdn              = aws_cloudfront_distribution.main.domain_name
  type              = "HTTPS"
  port              = 443
  resource_path     = "/api/v1/products?size=1"
  request_interval  = 30
  failure_threshold = 3
  tags              = { Name = "${local.name}-shop" }
}

resource "aws_sns_topic" "alerts_us_east_1" {
  provider = aws.us_east_1
  name     = "${local.name}-alerts"
}

resource "aws_sns_topic_subscription" "alerts_us_east_1" {
  provider  = aws.us_east_1
  topic_arn = aws_sns_topic.alerts_us_east_1.arn
  protocol  = "email"
  endpoint  = var.alert_email
}

resource "aws_cloudwatch_metric_alarm" "shop_down" {
  provider            = aws.us_east_1
  alarm_name          = "${local.name}-shop-down"
  namespace           = "AWS/Route53"
  metric_name         = "HealthCheckStatus"
  dimensions          = { HealthCheckId = aws_route53_health_check.shop.id }
  statistic           = "Minimum"
  period              = 60
  evaluation_periods  = 2
  threshold           = 1
  comparison_operator = "LessThanThreshold"
  alarm_actions       = [aws_sns_topic.alerts_us_east_1.arn]
  ok_actions          = [aws_sns_topic.alerts_us_east_1.arn]
}
