# Sign-in and sign-up run a deliberately slow password hash without authentication. The application caps how many run at
# once, which keeps the shop up, but a flood would still lock real customers out. Here each address gets 100 of those
# requests per five minutes. CloudFront is where the real addresses are known; the instance only sees CloudFront's.
# WAF compares the path as sent, still percent-encoded, so it is decoded first: otherwise /api/v1/%61uth/token would
# reach the sign-in without being counted. Other spellings (//, /./, ;, %2F) the application refuses with a 400 before
# any password is checked.
# About 6 US dollars a month (web ACL, one rule, requests).
resource "aws_wafv2_web_acl" "main" {
  provider = aws.us_east_1 # web ACLs for CloudFront live there
  name     = "${local.name}-limits"
  scope    = "CLOUDFRONT"

  default_action {
    allow {}
  }

  rule {
    name     = "sign-in-per-address"
    priority = 1

    action {
      block {}
    }

    statement {
      rate_based_statement {
        limit              = 100
        aggregate_key_type = "IP"

        scope_down_statement {
          or_statement {
            statement {
              byte_match_statement {
                search_string         = "/api/v1/auth/"
                positional_constraint = "STARTS_WITH"
                field_to_match {
                  uri_path {}
                }
                text_transformation {
                  priority = 0
                  type     = "URL_DECODE" # the application decodes /api/v1/%61uth/token into the sign-in path
                }
                text_transformation {
                  priority = 1
                  type     = "LOWERCASE"
                }
              }
            }
            statement {
              byte_match_statement {
                search_string         = "/api/v1/accounts"
                positional_constraint = "STARTS_WITH"
                field_to_match {
                  uri_path {}
                }
                text_transformation {
                  priority = 0
                  type     = "URL_DECODE" # the application decodes /api/v1/%61uth/token into the sign-in path
                }
                text_transformation {
                  priority = 1
                  type     = "LOWERCASE"
                }
              }
            }
          }
        }
      }
    }

    visibility_config {
      cloudwatch_metrics_enabled = true
      metric_name                = "sign-in-per-address"
      sampled_requests_enabled   = true
    }
  }

  visibility_config {
    cloudwatch_metrics_enabled = true
    metric_name                = "${local.name}-limits"
    sampled_requests_enabled   = true
  }
}
