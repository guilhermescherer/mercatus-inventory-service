# mercatus-inventory-service

Serviço responsável por estoque físico, quantidades reservadas/comprometidas,
reservas por pedido e movimentos imutáveis de estoque.

## Execução local

Pré-requisitos: Java 25, Maven 3.9+, Docker com acesso ao daemon e acesso ao parent
`com.mercatus:mercatus-parent:1.0.0` no GitHub Packages ou no repositório Maven local.

O serviço usa Spring Boot 4.1, Spring MVC, Spring Security (OAuth2 Resource Server, JWT), JPA, Flyway, PostgreSQL 17, Kafka e springdoc.
Os testes usam JUnit Jupiter 6, AssertJ, ArchUnit e Testcontainers. A estrutura
segue Ports & Adapters: domínio puro em `domain`, casos de uso e portas em
`application`, persistência e scheduler em `infrastructure` e API em `web`.

Para preparar o parent localmente, a partir deste repositório:

```bash
mvn -version
mvn -f ../mercatus-parent/pom.xml install
```

O Maven precisa usar JDK 25; ajuste `JAVA_HOME` antes do build se necessário.
O parent é consumido do GitHub Packages. Configure `MAVEN_USERNAME` e
`MAVEN_PASSWORD` no ambiente com acesso de leitura ao pacote e use
`mvn -s .mvn/settings.xml verify`; não coloque tokens em arquivos versionados.
Consulte o [README do parent](../mercatus-parent/README.md) para resolução e publicação.

O workflow `.github/workflows/ci.yml` executa em pushes e PRs para `main`, com
JDK 25 e `mvn -B -s .mvn/settings.xml verify`. Ele usa `github.actor` e
`GITHUB_TOKEN` com `packages: read`.

Precisa de um PostgreSQL 17 com o database `inventory` (padrão `localhost:5432`, usuário e senha `mercatus`), de um Kafka com os tópicos da saga (padrão `localhost:9092`) e do Keycloak com o realm `mercatus` (padrão `http://localhost:8180`). As definições do database, dos tópicos, do realm e dos clientes estão no [Platform](../mercatus-platform/README.md).

Dentro deste repositório:

```bash
mvn verify
mvn spring-boot:run -Dspring-boot.run.arguments=--server.port=8083
```

O Maven deve estar usando Java 25 (`mvn -version`). Se necessário, selecionar
um JDK 25 instalado por `JAVA_HOME` e `PATH` antes de executar os comandos.
Os testes de integração usam containers próprios de PostgreSQL 17.

## Configuração

| Propriedade/variável | Padrão |
|---|---|
| `INVENTORY_DB_URL` | `jdbc:postgresql://localhost:5432/inventory` |
| `INVENTORY_DB_USER` | `mercatus` |
| `INVENTORY_DB_PASSWORD` | `mercatus` |
| `SERVER_PORT` | `8080` (usar porta própria ao executar vários serviços) |
| `MERCATUS_ISSUER_URI` | `http://localhost:8180/realms/mercatus` (issuer dos tokens JWT) |
| `MERCATUS_AUDIENCE` | `inventory-service` (valor que o claim `aud` do token precisa conter) |
| `inventory.reservation.ttl` | `PT30M` |
| `inventory.reservation.expiry-interval-ms` | `60000` |
| `inventory.reservation.expiry-batch-size` | `100` |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` |
| `INVENTORY_COMMANDS_TOPIC` | `inventory.commands.v1` |
| `INVENTORY_EVENTS_TOPIC` | `inventory.events.v1` |
| `OUTBOX_POLL_INTERVAL_MS` | `500` |
| `OUTBOX_BATCH_SIZE` | `100` |
| `OUTBOX_SEND_TIMEOUT` | `10s` |

Mensagens para o Kafka são gravadas na tabela `outbox_message`, na mesma
transação do dado de negócio, e enviadas por um publicador periódico; se o
broker estiver fora, ficam pendentes e saem quando ele volta. Mensagens
recebidas são registradas em `inbox_message` pelo `messageId`, para que uma
repetição não tenha efeito. O serviço sobe mesmo sem Kafka. Para executar
localmente com mensageria, suba também o perfil `events` do Platform.

Quando uma mensagem recebida falha, o tratamento depende do tipo da falha. Contrato
inválido (JSON quebrado, campo obrigatório ausente) vai direto para
`inventory.commands.v1-dlt`. Falha de infraestrutura (banco indisponível, timeout, lock) é tentada
de novo sem limite, com espera de 1 s dobrando até 30 s: a partição fica parada até a
dependência voltar, e a ordem por pedido se mantém. Qualquer outra falha tem 3
tentativas (esperas de 1 s e 2 s) e vai para `inventory.commands.v1-dlt`. A mensagem na DLT mantém
chave, valor e partição, e traz nos headers `kafka_dlt-*` o tópico, a partição e o
offset de origem e a exceção; o envio gera um log `ERROR` com esses dados. Para
reprocessar, produza a mensagem de novo em `inventory.commands.v1` com a mesma chave; se ela já
tiver sido aplicada, a inbox a ignora. Mensagem de tipo desconhecido é ignorada com
log `WARN`.

O Inventory consome o comando `ReserveInventory` do tópico `inventory.commands.v1`
e responde em `inventory.events.v1` com `InventoryReserved` (`reservationId`,
`expiresAt`) ou `InventoryReservationFailed` (`OUT_OF_STOCK`, inclusive para SKU sem
estoque cadastrado). A reserva continua tudo-ou-nada e idempotente por `orderId`;
o mesmo `messageId` recebido de novo é ignorado. Falhas técnicas no processamento
fazem a mensagem ser entregue de novo, com espera crescente.

No mesmo tópico de comandos chega `ReleaseReservation` (`orderId`,
`reservationId`), que devolve o saldo pela mesma regra do endpoint REST de
liberação e responde:

| Situação da reserva | Resposta | Saldo |
|---|---|---|
| `RESERVED`, `CONFIRMED` ou já `RELEASED` | `ReservationReleased` | devolvido uma única vez |
| `EXPIRED` | `ReservationExpired` | intocado (já voltou na expiração) |
| inexistente, de outro pedido ou `CONSUMED` | nenhuma; log de erro | intocado |

Quando a expiração automática vence uma reserva, o serviço grava
`ReservationExpired` (`orderId`, `reservationId`, `expiresAt`) na outbox na mesma
transação que devolve o saldo: ou as duas coisas acontecem, ou nenhuma. A reserva
criada por mensagem guarda o `correlationId` do comando, e o evento de expiração o
reaproveita; reservas criadas pela API usam o `orderId` como correlação. Os
endpoints REST de reserva não publicam eventos.

Propriedades Spring podem ser fornecidas por argumentos `--nome=valor`.
O perfil `local` desativa a saída estruturada de logs para facilitar a leitura.
A aplicação usa `/api/v1`, logs ECS, correlation ID e health do Actuator.
Com a porta `8083` do exemplo:

- OpenAPI: http://localhost:8083/api/v1/v3/api-docs
- Swagger UI: http://localhost:8083/api/v1/swagger-ui/index.html
- Health: http://localhost:8083/api/v1/actuator/health
- Ping: http://localhost:8083/api/v1/ping

Para usar o perfil `local`, acrescente `-Dspring-boot.run.profiles=local` ao
comando Maven. O filtro recebe ou gera `X-Correlation-Id` e o devolve na resposta.

## API

| Operação | Método e caminho (após `/api/v1`) | Sucesso |
|---|---|---|
| Entrada | `POST /stock/{skuCode}/receipts` | `202` |
| Consulta de saldo | `GET /stock/{skuCode}` | `200` |
| Ajuste | `POST /stock/{skuCode}/adjustments` | `204` |
| Criar reserva | `POST /reservations` | `201`, com `reservationId` |
| Confirmar | `POST /reservations/{id}/confirm` | `204` |
| Liberar | `POST /reservations/{id}/release` | `204` |
| Consumir | `POST /reservations/{id}/consume` | `204` |

```bash
curl -X POST http://localhost:8083/api/v1/stock/SHIRT-P/receipts \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"quantity":10}'

curl -X POST http://localhost:8083/api/v1/stock/SHIRT-P/adjustments \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' -d '{"delta":-2,"reason":"Damaged units"}'

curl -X POST http://localhost:8083/api/v1/reservations \
  -H "Authorization: Bearer $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{"orderId":"b4986ca0-a081-4531-bf53-06638881eeb2","lines":[{"skuCode":"SHIRT-P","quantity":3}]}'
```

`GET /api/v1/stock/{skuCode}` retorna `skuCode`, `onHand`, `reserved`,
`committed` e `available`. A criação de reserva recebe `orderId` e uma lista
não vazia de `lines`, cada uma com `skuCode` e `quantity` positiva; SKUs repetidos
são rejeitados. O retorno contém `reservationId`, usado nas ações de confirmar,
liberar e consumir. Repetir a criação para o mesmo pedido retorna o mesmo ID,
também com `201`, sem substituir os itens.

A entrada cria o saldo do SKU quando necessário. Reservas e ajustes exigem
saldo cadastrado no Inventory; não há consulta ao Catalog para validar o código.
Embora a entrada responda `202`, o processamento atual ocorre na requisição,
com transação no banco.

Ajuste exige SKU existente, delta diferente de zero e motivo não vazio. Não pode
reduzir estoque disponível abaixo de zero. Erros usam Problem Details: validação
ou corpo inválido `400`, recurso inexistente `404`, conflito de persistência `409`
e violação de domínio `422`.

## Segurança

Todas as rotas da API acima exigem `Authorization: Bearer <token>` com o papel
`OPERATOR` (o papel `ADMIN`, composto no realm, o inclui). Ficam públicas apenas
`GET /ping`, `/actuator/health`, `/actuator/info` e o OpenAPI (`/v3/api-docs`,
`/swagger-ui`); qualquer outra rota é negada.

O token é um JWT do realm `mercatus` do Keycloak: o serviço confere assinatura
(chaves públicas do realm, obtidas em `<issuer>/protocol/openid-connect/certs` e
mantidas em cache), issuer, validade e audience (o claim `aud` precisa conter
`inventory-service`; um token emitido só para outro serviço recebe `401`), e lê os
papéis de `realm_access.roles`.
Sem token ou com token inválido, expirado, de outro issuer ou emitido para outro serviço, a resposta é `401`
com `WWW-Authenticate: Bearer`; papel sem permissão recebe `403`; se o token não
puder ser verificado porque as chaves do Keycloak estão inacessíveis, `503`.
Todas em Problem Details e com `X-Correlation-Id`. O serviço inicia mesmo com o
Keycloak fora do ar.

Os comandos e eventos Kafka da saga não passam por essa verificação: a
segurança se aplica à API HTTP.

Tokens de usuário saem do fluxo Authorization Code + PKCE do cliente público `mercatus-web`: o login é feito na página do Keycloak e o código devolvido é trocado pelo token. Os endpoints pedem o papel `OPERATOR`. O passo a passo, o cadastro de usuários, como dar papéis e os clientes do realm estão no [README do Platform](../mercatus-platform/README.md).

## Consistência e histórico

`available = onHand - reserved - committed`. Confirmar move reservado para
comprometido; liberar devolve disponibilidade; consumir reduz comprometido e
estoque físico. Apenas entrada, ajuste e consumo geram movimentos físicos:
`RECEIPT` positivo, `ADJUSTMENT` com sinal e motivo, `SHIPMENT` negativo.
A soma dos movimentos por SKU corresponde a `onHand`.

Transições bloqueiam primeiro a reserva, depois os SKUs em ordem crescente,
até o commit/rollback. Entrada e ajuste bloqueiam somente estoque. A criação
adquire atomicamente o `orderId` por inserção com tratamento de conflito antes de
alterar saldos. Chamadas repetidas retornam a reserva original, inclusive terminal,
sem substituir linhas. Saldo, movimento e estado são persistidos na mesma transação.

A expiração seleciona candidatos por vencimento/ID e usa uma transação por
reserva, revalidando estado e prazo sob lock. Cada execução tenta no máximo
`expiry-batch-size` candidatos. O cursor avança entre ciclos mesmo após falhas;
ao terminar a varredura, volta ao início e tenta novamente os pendentes. O limite
temporal fica fixo durante a varredura, para que novos vencimentos não adiem
indefinidamente essa retomada. O progresso fica em memória por instância e
reinicia ao subir a aplicação. Falhas são registradas e não revertem outras expirações.
A confirmação de pagamento ainda não está integrada; quando estiver, o TTL
precisará ser maior que o prazo de pagamento.

O lock pessimista foi escolhido após comparação já realizada pelo responsável
pelo projeto. A localização do relatório de latência ainda precisa ser vinculada;
esta entrega não repete o benchmark nem atribui resultados numéricos a ele.

## Schema inicial e reconciliação

O schema do Inventory está consolidado em `V1__inventory.sql`: estoque,
reservas, linhas e movimentos, com suas constraints e índices. Essa migration
inicializa um banco vazio. Os movimentos começam pelas operações da aplicação;
não há geração de saldo de abertura nem migração de schemas anteriores.

Para conferir a igualdade entre estoque físico e histórico:

```sql
SELECT s.sku_code, s.on_hand, COALESCE(SUM(m.quantity), 0) AS movement_balance
FROM stock_item s
LEFT JOIN stock_movement m ON m.sku_code = s.sku_code
GROUP BY s.sku_code, s.on_hand
HAVING s.on_hand <> COALESCE(SUM(m.quantity), 0);
```

O resultado deve ser vazio. A aplicação não oferece atualização/exclusão de
movimentos nem exclusão em cascata; `SHIPMENT` é único por reserva e SKU.

## Testes

```bash
mvn test
mvn verify
```

`mvn test` executa os testes locais de domínio, aplicação, validação e
arquitetura; `mvn verify` também executa os testes `*IT` com PostgreSQL real
(e Kafka nos testes de mensageria). Testcontainers cria containers próprios e
não exige que o Compose esteja iniciado.

`CommandDeadLetterIT` cobre a falha no consumo: contrato inválido vai para a DLT sem nova
tentativa, uma falha de dado vai depois de 3 tentativas, e um lock que impede o acesso
ao banco segura a mensagem até ser liberado, sem DLT; nos dois primeiros casos a mensagem seguinte
é processada.

`InventorySecurityIT` cobre rotas públicas, ausência de token, token malformado,
assinado por chave desconhecida, expirado, de outro issuer, sem audience e com a audience de outro serviço, `403` por papel,
rotas sem regra e a matriz de papéis por endpoint;
`InventoryIdentityProviderOutageIT`, o serviço com o Keycloak inacessível (`401`
sem token, `503` com token). Os testes de integração não usam o Keycloak:
`TestTokens` gera um par de chaves RSA em memória a cada execução, assina os JWTs
e publica a chave pública num servidor HTTP local, no mesmo formato JWKS do
Keycloak; o serviço é apontado para ele por `jwk-set-uri`, mantendo a validação
de issuer e audience. Nenhuma chave é versionada.
