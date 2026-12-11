# Order Service

[![CI](https://github.com/cezarnovaes/order-service/actions/workflows/ci.yml/badge.svg)](https://github.com/cezarnovaes/order-service/actions/workflows/ci.yml)

*[Read in English](README.md)*

O backend de uma loja virtual, construído em torno do que dá errado numa: duas pessoas comprando a última unidade,
um pedido enviado duas vezes, o pagamento de um pedido que acabou de ser cancelado, o Kafka fora do ar, um relatório
que demora demais.

**Java 25 · Spring Boot 4 · PostgreSQL 18 · Kafka · Testcontainers · GitHub Actions · Terraform (AWS, validado, nunca publicado)**

![A página de demonstração: 60 pedidos, 10 unidades, exatamente 10 vendas](docs/images/lab.png)

## Como rodar

Você só precisa do Docker.

```bash
git clone https://github.com/cezarnovaes/order-service.git
cd order-service
docker compose up --build
```

Abra **http://localhost:8080** e aperte os botões. A primeira vez leva alguns minutos: a imagem é construída e são
carregados dois anos de vendas de uma loja real (36 mil vendas, 780 mil itens, [dados públicos](src/main/resources/demo/README.md)).

| | |
|---|---|
| Documentação da API (Swagger) | http://localhost:8080/swagger-ui.html |
| Logins de teste, senha `demo1234` | `ana@example.com` e `bruno@example.com` (clientes), `admin@example.com` |
| Banco de dados | `localhost:5433`; banco, usuário e senha `orders` |

`scripts/smoke-test.sh` compra, paga e confere o relatório como um cliente faria. Usa os logins da demonstração e precisa de bash (Git Bash no Windows) e `curl`; sem `jq`, pega um emprestado do Docker.

Alguma porta ocupada? Crie um arquivo `.env` com, por exemplo, `APP_PORT=8090`. As outras são `DB_PORT`, `KAFKA_PORT`,
`MANAGEMENT_PORT`, `PROMETHEUS_PORT`, `ALERTMANAGER_PORT` e `GRAFANA_PORT`. Para recomeçar do zero: `docker compose down -v`.

## Seis problemas e suas soluções

| Problema | Solução | Medido ou provado por |
|---|---|---|
| [Vender a mesma unidade duas vezes](docs/cases.md#1-selling-the-same-unit-twice) | Verificar e descontar num único `UPDATE` | 500 unidades, 1.000 compradores: a versão ingênua vendeu 1.000, esta vende 500 |
| [O cliente clica duas vezes](docs/cases.md#2-the-customer-clicks-twice) | `Idempotency-Key`, garantida por chave primária | 32 cópias simultâneas geram um pedido |
| [Dinheiro de um pedido morto](docs/cases.md#3-money-for-a-dead-order) | Trava na linha e uma lista de revisão | Testes que forçam cada um a chegar primeiro |
| [O Kafka caiu](docs/cases.md#4-kafka-is-down) | Outbox transacional | A CI sobe sem Kafka, depois o desliga, e continua vendendo |
| [O relatório lento](docs/cases.md#5-the-slow-report) | Projeção alimentada por eventos | Vendas reais: **185 ms para 103 ms**; 1 milhão de pedidos gerados: **703 ms para 22 ms** ([por quê](docs/cases.md#5-the-slow-report)) |
| [O dinheiro bate?](docs/cases.md#6-does-the-money-match) | Um único comando em vez de consultas por linha | 50 mil linhas: **39 s para 1,3 s** |

[Como os números foram medidos, e como repetir](docs/benchmarks.md). A parte de que mais gosto é
[o que o teste de carga encontrou](docs/cases.md#what-the-load-test-found) quando todos os testes já estavam verdes.
A documentação detalhada está em inglês: [casos](docs/cases.md), [medições](docs/benchmarks.md) e [decisões](docs/decisions.md).

## Como as partes se encaixam

```mermaid
flowchart LR
    client([Cliente]) -- "faz o pedido" --> order
    gateway([Gateway de pagamento]) -- "webhook assinado" --> payment
    subgraph app [order-service]
        payment --> order
        order -- "reserva estoque" --> catalog
        order -- "mesma transação" --> outbox
        reporting
        reconciliation
    end
    outbox -- relay --> kafka[(Kafka)]
    kafka --> reporting
    order & catalog & payment & outbox & reporting & reconciliation --- pg[(PostgreSQL)]
```

Uma aplicação só, dividida por área de negócio. Cada pacote em [`com.cezar.orders`](src/main/java/com/cezar/orders) é uma
área, e [um teste](src/test/java/com/cezar/orders/ArchitectureTest.java) quebra o build se elas passarem a depender umas das
outras em círculo. Os motivos desta e de outras escolhas estão em [docs/decisions.md](docs/decisions.md).

Um bom lugar para começar a ler: [`PlaceOrder`](src/main/java/com/cezar/orders/order/PlaceOrder.java), umas 120 linhas.

## Testes

```bash
./mvnw verify      # precisa do JDK 25 ou mais novo, e do Docker rodando
```

A maioria dos 170 e poucos testes roda contra um PostgreSQL e um Kafka de verdade, porque travas, chaves únicas e offsets
de consumidor são justamente o que um mock erraria. Os importantes disparam muitas threads ao mesmo tempo e conferem se o
estoque e o dinheiro continuam batendo. O build falha abaixo de 90% das linhas cobertas, e as regras de alerta têm
[testes próprios](monitoring/alerts.test.yml).

## Acompanhando o funcionamento

![Requisições, tempos de resposta, o outbox e as conexões com o banco durante o teste de carga](docs/images/monitoring.png)

```bash
docker compose --profile monitoring up --build
```

sobe também Prometheus, Alertmanager e Grafana, com um painel em **http://localhost:3000**. Os [alertas](monitoring/alerts.yml)
vigiam o que passaria despercebido, porque as vendas continuam: eventos que não chegam ao Kafka, um relatório de vendas
que para de se atualizar, ou o dinheiro de um cliente parado três dias na lista de revisão. As três cobranças em dobro
mais recentes da demonstração ficam lá de propósito, então esse último dispara se a stack rodar alguns dias; resolvê-las
o apaga. Eles se acumulam em http://localhost:9093; para ser avisado, coloque Slack ou e-mail no
[alertmanager.yml](monitoring/alertmanager.yml).

Toda resposta traz um `X-Request-Id`, e toda linha de log daquela requisição o mostra, então uma falha pode ser seguida
nos logs. Na AWS os logs saem em JSON, um objeto por linha.

## Entrega

Para rodar sem os dados de exemplo, comece de um banco vazio (`docker compose down -v`) e coloque no `.env`
`SPRING_PROFILES_ACTIVE=` (vazio), `JWT_SECRET` e `PAYMENT_WEBHOOK_SECRET` (32 caracteres ou mais), mais `ADMIN_EMAIL` e
`ADMIN_PASSWORD` para o primeiro administrador. Num banco preenchido pela demonstração, a aplicação se recusa a subir:
os logins dela, inclusive o de administrador, têm a senha publicada acima. A página em http://localhost:8080 faz parte da
demonstração e vai embora com ela (o endereço passa a responder 401, como qualquer caminho da API sem token); a API e o
Swagger continuam.

Todo push na `main` [roda os testes, sobe tudo sem Kafka, faz uma compra, repete com o Kafka parado](.github/workflows/ci.yml),
procura vulnerabilidades conhecidas na imagem (Trivy; o CodeQL lê o código num [workflow próprio](.github/workflows/codeql.yml)),
e só então publica a imagem que testou, com uma atestação assinada de onde ela veio (no registro de pacotes do repositório, privado até alguém publicar na AWS). [`infra/`](infra) descreve um ambiente AWS em Terraform, publicado por um
[workflow manual](.github/workflows/deploy.yml) que não guarda chave da AWS, só é aceito pela AWS como está na `main` e
só publica uma imagem atestada pela CI, pelo digest. Ele sobe sem os dados e logins de demonstração, a não ser que se peça. É validado na CI, mas nunca foi
aplicado, porque custa dinheiro.

## O que não faz

- Estornos: as cobranças a estornar são encontradas e listadas, mas devolver o dinheiro é papel do gateway.
- Confirmar e-mails: o cadastro é básico de propósito. O limite de requisições por endereço fica na frente da aplicação,
  no WAF em [infra/](infra/waf.tf); a aplicação só limita quantas verificações de senha rodam ao mesmo tempo.
  Um cliente pode ter no máximo dez pedidos não pagos (a demonstração permite mais, para os botões continuarem
  funcionando), mas eles podem segurar muitas unidades, e clientes inventados poderiam segurar mais.
- Revogar um login: um token vale pelos seus 30 minutos, então uma permissão retirada só vale quando ele expira.
- Vários depósitos: o estoque é um número por produto, e um produto muito disputado vende uma unidade de cada vez.

## Licença

Código: [MIT](LICENSE). Dados de demonstração: [CC BY 4.0](src/main/resources/demo/README.md).
