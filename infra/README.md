# AWS environment

```mermaid
flowchart LR
    user([Browser]) -- HTTPS --> cf[CloudFront] -- "port 8080" --> ec2["EC2 t3.small<br/>application + Kafka"]
    ec2 -- private network --> rds[(RDS PostgreSQL)]
    github[GitHub Actions] -- "short-lived token" --> ssm[Systems Manager] --> ec2
```

**It costs about 35 US dollars a month while it exists**, and a budget alert warns by e-mail. It has been validated but
never applied, so expect to fix something the first time.

```bash
terraform init
terraform apply -var alert_email=you@example.com
```

Then copy the three `AWS_*` outputs into the repository variables (Settings, Secrets and variables, Actions, Variables),
make the image public in the repository's Packages, and run the *Deploy to AWS* workflow. `terraform destroy` removes everything.

To rotate the passwords, raise `secrets_version`, apply and deploy right away: the database changes its password at once, and the
running application only learns the new one when it is deployed.

There is one thing to know before using it for real: it starts the `demo` profile, whose logins are public.
