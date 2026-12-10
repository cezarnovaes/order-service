ephemeral "random_password" "secret" {
  for_each = local.secrets
  length   = 40
  special  = false
}

locals {
  secrets = toset(["DB_PASSWORD", "JWT_SECRET", "PAYMENT_WEBHOOK_SECRET", "ADMIN_PASSWORD"])
}

# "wo" = write-only: Terraform sends the value to AWS but never stores it in its state
resource "aws_ssm_parameter" "secret" {
  for_each         = local.secrets
  name             = "/${local.name}/${each.key}"
  type             = "SecureString"
  value_wo         = ephemeral.random_password.secret[each.key].result
  value_wo_version = var.secrets_version
}

# Read back from the parameter, so that the database and the application can never disagree about it
ephemeral "aws_ssm_parameter" "db_password" {
  arn = aws_ssm_parameter.secret["DB_PASSWORD"].arn
}

resource "aws_db_subnet_group" "main" {
  name       = local.name
  subnet_ids = aws_subnet.private[*].id
}

resource "aws_db_instance" "main" {
  identifier                 = local.name
  engine                     = "postgres"
  engine_version             = "18"
  instance_class             = "db.t4g.micro"
  allocated_storage          = 20
  storage_type               = "gp3"
  storage_encrypted          = true
  db_name                    = "orders"
  username                   = "orders"
  password_wo                = ephemeral.aws_ssm_parameter.db_password.value
  password_wo_version        = var.secrets_version
  db_subnet_group_name       = aws_db_subnet_group.main.name
  vpc_security_group_ids     = [aws_security_group.database.id]
  publicly_accessible        = false
  backup_retention_period    = 1
  skip_final_snapshot        = true # sample data only; a real store must keep the final snapshot
  apply_immediately          = true
  auto_minor_version_upgrade = true
}
