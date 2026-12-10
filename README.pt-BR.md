# Order Service

[![CI](https://github.com/cezarnovaes/order-service/actions/workflows/ci.yml/badge.svg)](https://github.com/cezarnovaes/order-service/actions/workflows/ci.yml)

*[Read in English](README.md)*

O backend de uma loja virtual, construído em torno do que dá errado numa: duas pessoas comprando a última unidade,
um pedido enviado duas vezes, o pagamento de um pedido que acabou de ser cancelado, o Kafka fora do ar, um relatório
que demora demais.

**Java 25 · Spring Boot 4 · PostgreSQL 18 · Kafka · Testcontainers · GitHub Actions · Terraform (AWS)**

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
| Logins de teste, senha `demo1234` | `ana@example.com` (cliente), `admin@example.com` |
| Banco de dados | `localhost:5433`; banco, usuário e senha `orders` |

Para ver gráficos do sistema funcionando (Prometheus e Grafana): `docker compose --profile monitoring up --build` e abra
**http://localhost:3000**.

Alguma porta ocupada? Crie um arquivo `.env` com, por exemplo, `APP_PORT=8090`. As outras são `DB_PORT`, `KAFKA_PORT` e
`MANAGEMENT_PORT`. Para recomeçar do zero: `docker compose down -v`.

## Seis problemas e suas soluções

| Problema | Solução | Medido ou provado por |
|---|---|---|
| [Vender a mesma unidade duas vezes](docs/cases.md#1-selling-the-same-unit-twice) | Verificar e descontar num único `UPDATE` | 500 unidades, 1.000 compradores: a versão ingênua vendeu 1.000, esta vende 500 |
| [O cliente clica duas vezes](docs/cases.md#2-the-customer-clicks-twice) | `Idempotency-Key`, garantida por chave primária | 32 cópias simultâneas geram um pedido |
| [Dinheiro de um pedido morto](docs/cases.md#3-money-for-a-dead-order) | Trava na linha e uma lista de revisão | Testes que forçam cada um a chegar primeiro |
| [O Kafka caiu](docs/cases.md#4-kafka-is-down) | Outbox transacional | A CI sobe sem Kafka, depois o desliga, e continua vendendo |
| [O relatório lento](docs/cases.md#5-the-slow-report) | Projeção alimentada por eventos | Vendas reais: **217 ms para 129 ms**; 1 milhão de pedidos gerados: **703 ms para 22 ms** ([por quê](docs/cases.md#5-the-slow-report)) |
| [O dinheiro bate?](docs/cases.md#6-does-the-money-match) | Um único comando em vez de consultas por linha | 50 mil linhas: **52 s para 1,2 s** |

O que [o teste de carga encontrou](docs/cases.md#what-the-load-test-found) quando todos os testes já estavam verdes é a
parte mais interessante. A documentação detalhada está em inglês: [casos](docs/cases.md), [medições](docs/benchmarks.md) e [decisões](docs/decisions.md).
