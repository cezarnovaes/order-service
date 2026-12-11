# AWS environment

```mermaid
flowchart LR
    user([Browser]) -- HTTPS --> cf[CloudFront] -- "port 8080" --> ec2["EC2 t3.small<br/>application + Kafka"]
    ec2 -- private network --> rds[(RDS PostgreSQL)]
    github[GitHub Actions] -- "short-lived token" --> ssm[Systems Manager] --> ec2
```

**It costs about 40 to 46 US dollars a month while it exists**, and a budget alert warns by e-mail. It has been validated but
never applied, so expect to fix something the first time.

```bash
terraform init
GITHUB_TOKEN=$(gh auth token) terraform apply -var alert_email=you@example.com
```

The GitHub token is for [github.tf](github.tf), which sets up the repository's side of the deploy (below).

Then copy the three `AWS_*` outputs into the repository variables (Settings, Secrets and variables, Actions, Variables),
make the image public in the repository's Packages, and run the *Deploy to AWS* workflow. `terraform destroy` removes everything.

To rotate the passwords, raise `secrets_version`, apply and deploy right away: the database changes its password at once, and the
running application only learns the new one when it is deployed. The administrator's new password applies on that start too.

What watches it: e-mails to `alert_email` when AWS sees the instance fail (it is also recovered or restarted
automatically), and when a health check stops getting the catalog through CloudFront. Confirm the subscription e-mails AWS
sends. The Prometheus alerts of the local setup are not deployed here.

The Terraform state stays on the machine that runs `apply`. For a team it would live in an S3 bucket with locking, so two
people cannot apply at once; for one person trying it out, a local file is enough.

It starts empty, without the demo data. The administrator logs in with `alert_email` and the password kept in the SSM
parameter `/order-service/ADMIN_PASSWORD` (Systems Manager, Parameter Store, show decrypted value). To show the demo to
someone instead, apply with `-var public_demo=true`: that brings the sample data, and also its public logins and a
page that signs payments, so anyone can mark orders as paid. Never with real customers.

Deploys take a full commit SHA from `main`, never `latest`, and three checks stand between a branch and the server:
- AWS trusts only `deploy.yml` as it is on `main`, running in the `demo` environment. GitHub's token names the workflow
  file and its branch because [github.tf](github.tf) asks it to, and the same file lets the `demo` environment run only
  from `main`, which only takes changes whose CI passed. A branch with an edited workflow gets no AWS access.
- The workflow checks with GitHub that the commit is on `main`, then that CI on `main` built and attested the image for
  that commit (`gh attestation verify`). A tag can be overwritten by anything allowed to push to the registry; a signed
  attestation cannot.
- The instance pulls the image by that digest, so it gets exactly the attested image. On AWS the workflow can only run
  the deploy script, through the `order-service-deploy` document, which rejects anything that does not look like a digest.
