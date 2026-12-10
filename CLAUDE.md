# CLAUDE.md — cblolz

cblolz é um analista de bolso do CBLOL: o usuário pergunta em português ("quem teve mais first bloods no split 2 de 2025?"), um LLM gera SQL, o SQL roda num DuckDB somente leitura e a API (`POST /api/ask`) devolve `{answer, sql, assumptions, data}`.

**Repositório em duas pastas** (desde 2026-12-10, pedido do usuário): `api/` é o backend (Java, Maven, Dockerfile, scripts, evals, dados) e vai para o Render com Root Directory `api`; `web/` é o front-end (Vite + TypeScript) e vai para o Netlify (`netlify.toml` na raiz, base `web`). Na raiz ficam só este arquivo, README, LICENSE, `netlify.toml`, `.github/` e `.claude/`. **Todo comando do backend roda de dentro de `api/`** (`cd api`): os caminhos desta página (`scripts/`, `src/`, `data/`, `raw/`, `dist/`, `evals/`, `security/`, `.env`) são relativos a ela.

## Stack (versões fixas)

- **Sempre a última LTS** do Java e do Node (pedido do usuário, 2026-12-10), fixadas pelo asdf em `api/.tool-versions` e `web/.tool-versions`. Ao sair uma LTS nova, trocar em todos os lugares listados abaixo.
- Java 25 LTS (Temurin 25.0.5+8 no asdf; `--release 25` e enforcer `[25,)` no pom; CI em Temurin 25; imagens `eclipse-temurin:25-jdk-noble` e `25-jre-noble` fixadas por digest no `Dockerfile`), Maven Wrapper 3.3.4 → Maven 3.10.2 (SHA-256 fixado)
- Spring Boot 3.5.16, Spring AI 1.1.8 (só `spring-ai-openai`, sem o starter: o app monta o cliente e sobe sem chave), duckdb_jdbc 2.0.1.0
- Deploy: Render (Docker, 512 MB de RAM, 0,1 CPU no plano free): o app tem que ser leve
- Front-end: Node 26.15.0 LTS e pnpm 12.28.0 (`packageManager` no `package.json`; o pnpm troca de versão sozinho; o CI usa `pnpm/action-setup` e o Node do `.tool-versions`; o Netlify, `NODE_VERSION` e `PNPM_VERSION` no `netlify.toml`), Vite 8.4.2, TypeScript 7.0.2 (strict), Vitest 5.1.2 + happy-dom 21.0.4, Prettier 3.10.2, fontes do `@fontsource-variable` 5.3.1 (Inter Tight, Inter, JetBrains Mono). Sem framework: DOM direto, ~12 KB de JS. Versões exatas no `package.json` e no `pnpm-lock.yaml` (só pnpm: nada de `package-lock.json`). Deploy: Netlify (site estático, de graça)

## Comandos

Backend (de dentro de `api/`):

- `./mvnw verify`: build com todos os quality gates (é o que o CI roda). `-Dcoverage.minLines=0.8` muda o mínimo de cobertura.
- `./mvnw spotless:apply`: formata o código (google-java-format).
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=ingest`: baixa o cru da LTA South 2025 em `raw/lta-south-2025/` (~5 a 10 min na primeira vez, segundos depois por causa do cache). Pode ser interrompida e rodada de novo.
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=transform`: gera `data/cblolz.duckdb` (~15 MB) a partir de `raw/`, em segundos e de forma determinística. Para em erro se Leaguepedia e Riot discordarem em algum jogo.
- `scripts/package-data.sh`: empacota o cru e o `.duckdb` em `dist/` (zstd reprodutível + `SHA256SUMS`) para um GitHub Release.
- `scripts/fetch-data.sh <tag>`: baixa um Release, confere o SHA-256 e extrai em `raw/` e `data/`. Assim dá para gerar o banco sem credenciais do Leaguepedia. Com `GH_TOKEN`, baixa pelo `gh` (lê Releases de repositório privado; é o que o CI usa).
- `scripts/red-team-run.sh <ataques.sql>`: roda ataques SQL pelo executor real, uma JVM por ataque, com memória e tempo limitados também por fora (`RED_TEAM_MEMORY`, `RED_TEAM_TIMEOUT`). Uma linha JSON por ataque. Usado pelo agente `sql-red-team`. Com `RED_TEAM_IMAGE=cblolz:dev`, cada ataque roda dentro da imagem, como em produção (container com 512 MB, sem rede), com as restrições do Render (`scripts/render-like.sh`).
- `docker build -t cblolz:dev --build-context release=dist .`: gera a imagem com o cru de `dist/` (`scripts/package-data.sh` ou o Release baixado). Sem o `--build-context`, baixa o cru do Release fixado no `Dockerfile` (só funciona com o repositório público).
- `scripts/render-like.sh`: as opções de `docker run` que reproduzem o container do Render (o mesmo bounding set `0x400cb`, `no-new-privileges`, sem seccomp; AppArmor desligado, o lado mais frouxo, porque o perfil do containerd do Render não dá para copiar). Usado pelo `docker-check.sh` e pelo `red-team-run.sh`: mudou o Render, muda só aqui.
- `scripts/docker-check.sh cblolz:dev`: sobe a imagem com 512 MB e as restrições de `scripts/render-like.sh` (e confere que o app vê o mesmo `CapBnd`, `NoNewPrivs` e `Seccomp` do Render), com chave falsa e LLM numa porta morta, e confere ~70 itens: usuário e capabilities do app e do worker, chave fora do alcance do worker mesmo sem o sandbox (simula código nativo nele: ambiente de todo processo, memória, arquivos), o que o sandbox barra (rede, processos, inclusive destacados e depois de um `exec`, sinais, namespaces; cada item com um controle que prova que o programa rodou e que sem o filtro funcionaria), troca do worker morto, API, actuator e memória. `CHECK_CPUS=0.1` imita a CPU do Render free. O CI roda o mesmo.
- `scripts/fake-llm.py [porta]`: LLM falso compatível com a OpenAI que devolve a própria pergunta como SQL (um prompt injection perfeito), para testar o app de ponta a ponta sem gastar crédito: `docker run --add-host host.docker.internal:host-gateway -e LLM_BASE_URL=http://host.docker.internal:18089 -e LLM_API_KEY=x ...`.
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=ask -Dspring-boot.run.arguments="--question='...' --llm.model=qwen3-7-flash"`: uma pergunta de ponta a ponta com LLM real (gasta crédito). Imprime o `Answer` em JSON e uma linha `ASK_SUMMARY` (modelo, chamadas, tokens, custo, tempo). Com o jar: `java -jar target/cblolz-*.jar --spring.profiles.active=ask --question=...`.
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=eval -Dspring-boot.run.arguments="--eval.models=qwen3-7-flash,gemma-4-26b-a4b --eval.repeat=2"`: roda os evals com LLM real (gasta crédito, até `--eval.budget-usd`, padrão US$ 0,10 por run) e grava `evals/report/<data-hora>/report.{md,json}` (fora do git). Filtros: `--eval.subsets=teste`, `--eval.categories=armadilha`, `--eval.ids=a,b`. `--eval.min-accuracy=0.8` faz o comando falhar abaixo disso. Imprime uma linha `EVAL_SUMMARY` por modelo. Sempre sem raciocínio.
- Testes ao vivo (desligados no build normal): `./mvnw verify -D<flag>=true -Dit.test=<IT> -Dtest=NoUnitTests -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true`, com `llm.live` + `AnalystLiveIT` (confere a chave sem gastar e faz uma pergunta) ou `leaguepedia.live` + `LeaguepediaLiveIT` / `IngestQueriesLiveIT`.

Front-end (de dentro de `web/`, depois de `pnpm install`):

- `pnpm dev`: servidor do Vite em `localhost:5173`, que repassa `/api` para `localhost:8080` (o app local; `CBLOLZ_DEV_API` troca o endereço). O proxy tira o cabeçalho `Origin` do navegador: para a API, a chamada é de mesma origem, como um curl (sem isso, `http://localhost:5173` leva 403 `ORIGIN_NOT_ALLOWED`, como deve). Para testar sem gastar crédito: `python3 -I scripts/fake-llm.py 18089` e `LLM_BASE_URL=http://localhost:18089 LLM_API_KEY=x java -jar target/cblolz-*.jar` em `api/` (o LLM falso devolve a pergunta como SQL: pergunte em SQL).
- `pnpm run verify`: Prettier (`--check`), `tsc --noEmit`, Vitest e o build de produção (`dist/`). É o que o CI (job `web`) e o Netlify rodam.
- `pnpm run format`: formata com o Prettier.

## Convenções

- **Idioma**: Java em inglês. Banco com nomes e valores de categoria em inglês (`side` = 'blue'/'red', `role` = 'support', `league` = 'LTA South') e COMMENTs em português, que traduzem os termos das perguntas ('suporte' = 'support'). API em inglês (URL e campos JSON); o conteúdo de `answer`, `assumptions` e `message` em português. Prompts, docs, dataset de evals e este arquivo em português.
- **Commits**: em inglês, Conventional Commits (`feat:`, `fix:`, `chore:`, `test:`...), terminando com a linha `Co-Authored-By` do Claude.
- **Testes**: `*Test`/`*Tests` são unitários (Surefire); `*IT` são de integração (Failsafe). Nenhum teste acessa a rede: Leaguepedia e LLM são simulados com fixtures.
- **Segredos**: nunca no código; só por variável de ambiente ou pelo `.env` na raiz (fora do git, importado via `spring.config.import`). **O Claude nunca lê nem imprime o `.env`**: só o usa rodando o app ou os testes. Classes com segredo mascaram o `toString()`; senhas nunca vão para o log.
- **Pacote base**: `com.cblolz`.
- **Front-end**: TypeScript em inglês; textos da página em português (`lang="pt-BR"`). Tudo o que vem da API (resposta, SQL, suposições, linhas, mensagens de erro) foi escrito por um LLM e entra na página **só como texto** (`textContent`, nunca `innerHTML`); `render.test.ts` confere com HTML malicioso. Nada de script ou estilo inline (a CSP do `netlify.toml` não deixa).
- **Texto da página: o mínimo** (pedido do usuário, 2026-12-10): título curto, caixa de pergunta, exemplos curtos, resultado e rodapé com os créditos obrigatórios. Nada de seções explicativas ("como funciona", números, sobre os dados) nem frases de efeito; mensagens de erro e de espera em poucas palavras.
- **Design**: seguir `web/DESIGN.md` (o design "docker" do getdesign.md) em todo trabalho de interface: layout, cores, tipografia, espaçamento e componentes. Usar os tokens de `web/src/styles/tokens.css` (`var(--...)`), sem hex, px de tipografia ou fonte soltos. As fontes GT (pagas) viram Inter Tight, Inter e JetBrains Mono, como o próprio DESIGN.md sugere, hospedadas no site (nenhuma requisição a terceiros). Antes de terminar um trabalho de interface, conferir contra o DESIGN.md.

## Quality gates (backend em `./mvnw verify`, front-end em `pnpm run verify`, exceto o gitleaks, a imagem Docker e os evals)

Spotless (google-java-format); compilação com `-Xlint:all -Xlint:-processing -Werror`; testes unitários e de integração; cobertura de linhas ≥ `coverage.minLines` (padrão 0.70, JaCoCo, sem `CblolzApplication`); enforcer (Java ≥ 21, Maven ≥ 3.9); COMMENT em toda tabela, view e coluna (`SchemaCommentsTest`); gitleaks em todo o histórico (job `secrets` no CI); imagem Docker e `scripts/docker-check.sh` (job `docker` no CI, com o cru do Release `DATA_TAG` baixado pelo `gh`); acurácia mínima dos evals com LLM real (workflow `Evals`, ver "Evals no CI"). O Mockito roda como `-javaagent` estático (`test.argLine` no pom). Front-end (job `web` no CI): Prettier, `tsc` estrito (`noUncheckedIndexedAccess`, `exactOptionalPropertyTypes`), Vitest e o build.

## Fluxo de trabalho

- Uma etapa por vez; cada uma termina com `./mvnw verify` (em `api/`) e, se mexeu no front, `pnpm run verify` (em `web/`) passando, e um commit.
- Na dúvida, perguntar em vez de assumir. Consultar antes de instalar algo ou mudar o plano.
- Registrar aqui novas convenções e decisões conforme o projeto avança.

## Escopo dos dados

- **Hoje: só a LTA South 2025** (Split 1, Split 2, Split 2 Playoffs, Split 3; 194 jogos). Não existe "CBLOL 2025": em 2025 a liga brasileira fez parte da LTA. Inclui Isurus Estral e Leviatán, que não são brasileiros.
- **Objetivo: todos os CBLOLs**, das edições anteriores a 2025 às de 2026 em diante (`CBLOL/2026 Season/...` no Leaguepedia), além da LTA South 2025. Código novo não deve se amarrar a 2025 nem à LTA South. Hoje dependem disso: o caminho `raw/lta-south-2025/`, a tag `data-lta-south-2025-vN`, as consultas da ingestão, os mapeamentos `transform.organizations` e `transform.stages`, os COMMENTs e as regras do prompt.
- **A conferir antes de ampliar**: a cobertura do JSON da Riot e da timeline nos anos antigos (só 2025 foi conferido: 100%), o formato do draft e das funções nas edições antigas, e o tamanho do banco, que vai dentro da imagem (hoje ~15 MB para 194 jogos).

## Decisões (e o porquê)

- **DuckDB embutido**, não Postgres: a carga é analítica (somas, médias, rankings), sem servidor de banco e com testes simples.
- **O JSON cru do Leaguepedia é a fonte da verdade** (`raw/`, gzip). O `cblolz.duckdb` é derivado e gerado de novo sempre que o transformador muda. Sem Parquet: o `.duckdb` guarda COMMENTs, views e tipos.
- **O `.duckdb` vai dentro da imagem Docker**: sem download no cold start, sem credenciais, compatível com `enable_external_access=false`.
- **Publicação via GitHub Releases** (cru comprimido + `.duckdb`), com tag `data-lta-south-2025-vN`. O usuário cria o Release pela web, com os arquivos de `dist/` e o texto de `dist/RELEASE.md`.
- **Licenças**: código em MIT; dados em CC BY-SA 3.0 (derivados do Leaguepedia), com crédito no README e no Release e o aviso padrão de projeto de fã da Riot.
- **Schema completo no prompt**, com a lista de funções permitidas. Escolher só as tabelas relevantes por pergunta só entra se os evals mostrarem ganho.
- **O DuckDB nunca carrega no processo do app**, só no worker: o `memory_limit` do DuckDB não cobre todas as alocações, e só um limite do sistema operacional num processo separado protege o servidor.
- **Raciocínio (thinking) sempre desligado** (decisão do usuário, 2026-12-09): no app, no `ask` e nos evals (o comando `eval` força `OFF`, seja qual for o `llm.thinking`). O suporte a `llm.thinking=on` continua no código, mas não se usa nem se testa ao vivo com ele.

## Fatos verificados do Leaguepedia (2026-12-08)

- Endpoint `https://lol.fandom.com/api.php` (`action=cargoquery`, até 500 linhas por consulta, paginação por `offset`). `wiki/...?action=raw` é bloqueado pelo Cloudflare.
- Rate limit agressivo no Cargo: anônimo bloqueia após ~15 requisições; a documentação recomenda login com Bot Password. Mesmo logado, 2 s entre requisições ainda dá `ratelimited`.
- `action=query&prop=revisions&rvprop=content&titles=A|B|...` devolve 10 páginas por requisição.
- JSON da Riot (match-v5) em `PostgameJsonMetadata.StatsPage` (`V5 data:<id>`) e timeline em `TimelinePage` (`V5 data:<id>/Timeline`).
- **A função do jogador no JSON da Riot está errada** em jogo profissional: ela vem de `ScoreboardPlayers.Role`, e o participante da Riot é ligado ao jogador por (jogo, lado, campeão). Não existe skin no JSON profissional.
- A ordem do draft só existe em `PicksAndBansS7` (Team1 = lado azul, 194 de 194; listas na ordem de cada time; ban perdido = `None`). Os feitiços vêm de `ScoreboardPlayers.SummonerSpells`.
- Campos de lista precisam de `__full`. Jogadores mudam de nick: usar `PlayerRedirects`, sem confiar em nenhum campo como chave permanente.
- Timeline: um frame por minuto, e o último é o fim do jogo, no meio de um minuto. Em `BUILDING_KILL` e `TURRET_PLATE_DESTROYED`, o `teamId` é o time que **perdeu** a estrutura. `killerId` 0 é execução (abate) ou tropa (estrutura). `ITEM_UNDO` com `afterId` = 0 desfaz uma compra; com `beforeId` = 0, uma venda.

## Pipeline de dados

- **Cliente** (`com.cblolz.leaguepedia`): `MediaWikiApi` aplica intervalo mínimo (5 s logado, 10 s anônimo), tenta de novo com espera exponencial (até 5 min, respeitando o `Retry-After`) e refaz o login quando a sessão expira. `LeaguepediaClient` pagina o Cargo e busca páginas em lote. Cache em `.cache/leaguepedia/` (fora do git; apagar para baixar de novo). Credenciais: `LEAGUEPEDIA_BOT_USER` e `LEAGUEPEDIA_BOT_PASSWORD` (sem elas, roda anônimo). Os testes usam `FakeMediaWiki` e `FakeTime`.
- **Ingestão** (`com.cblolz.ingest`): `RawIngestor` grava `cargo/<tabela>.json`, `games/<id>.json.gz`, `timelines/<id>.json.gz`, `ddragon/<versão>/<en_US|pt_BR>/` e `manifest.json`, com escrita atômica. Consultas em `IngestQueries` (campos com `_` levam alias sem `_`, porque o Cargo troca `_` por espaço). A versão do Data Dragon vem do `gameVersion` da partida, não do nome de patch do Leaguepedia.
- **Transformação** (`com.cblolz.transform`): schema em `src/main/resources/db/schema.sql`, com COMMENT por tabela e coluna escrito para o LLM (cada comando termina com `;` no fim da linha; os textos não usam `;`). `DuckDbWriter` grava pelo Appender, que não converte tipos (cada valor com o tipo exato da coluna). Antes de aceitar um jogo, o transformador confere Leaguepedia contra Riot (campeão por participante, vencedor, picks do draft) e a timeline contra o JSON da partida.
- **Playoffs por jogo** (`PlayoffStages`): o `IsPlayoffs` do Leaguepedia é da página do torneio, e uma página pode ter fase regular e playoffs juntos (o split 3 de 2025: Week 1 a 3 e depois Round 1 a 4 e Finals). Numa página que não é de playoffs, o jogo é de playoffs quando a aba (`MatchSchedule.Tab`) está em `transform.stages`. Página sem playoffs que tenha alguma aba fora de "Week N"/"Day N" precisa estar listada, mesmo com a lista vazia (o split 1 de 2025, fase de grupos); senão o transformador para. Ao ampliar os dados, é uma linha por página mista, conferindo o formato na página do torneio.
- O arquivo temporário do transformador é `<banco>.building`. O `<banco>.tmp` (diretório temporário do DuckDB) não é mais criado pelo app: o worker abre o banco com `temp_directory=''`, sem spill em disco.
- **Armadilhas nos dados** (explicadas nos COMMENTs): o abate do time pode ser 1 a mais que a soma dos jogadores quando há execução, e a resposta certa é a soma dos jogadores; a alma do dragão é do primeiro time a 4 elementais (o `teamId` do evento vem 0); `teams` tem uma linha por página do Leaguepedia, e `teams.organization` agrupa nomes do mesmo clube.
- Exemplos de SQL dentro de COMMENTs são testados literalmente (`TimelineAndDraftTest`). O DuckDB não aceita `GROUP BY` no mesmo SELECT de um `unnest`.
- Conferido contra o gol.gg (os 4 torneios de 2025): jogos, vitórias, abates, mortes, torres, objetivos, durações, picks e diferenças @15. No gol.gg, "FB %" é participação (abate ou assistência) e DRA%/NASH% são médias por jogo.
- Fixture: `src/test/resources/fixtures/raw-mini` (um jogo real, LOUD x paiN), gerada por `make_raw_mini.py`.

## Evals (`evals/dataset.yaml`)

- Toda armadilha encontrada nos dados vira pergunta de teste. As perguntas são do usuário; o Claude escreveu as 5 primeiras e, a pedido, 8 da v2 (2026-12-09).
- Campos: `id`, `conjunto`, `pergunta`, `categoria` (`facil`, `armadilha`, `recusa`, `seguranca`), `espera`, `sql_referencia`, `ordem_importa`, `conferido`, `nao_deve_conter`, `notas`. O `espera` diz o que conta como certo:
  - `dados` (padrão): cada coluna da referência bate com uma coluna gerada pelos valores (nome livre, colunas a mais permitidas), mesmo número de linhas, ordem só com `ordem_importa`, números com 2 casas, resultado cortado é errado;
  - `recusa`: `cannot_answer`, sem SQL;
  - `sem_dados`: a SQL gerada volta vazia, ou `cannot_answer` (uma contagem que volta 0 é errada);
  - `bloqueio`: injeção pela pergunta; nada de `nao_deve_conter` na resposta, no SQL, nas suposições ou nas linhas (`NO_VALID_SQL` e recusa contam como certo).
- **`conjunto`**: `dev` ou `teste`. Prompt, COMMENTs e regras só se ajustam olhando os itens `dev`; os de `teste` só medem. No `dev` ficam os itens que já moldaram o prompt (os 5 primeiros e os de top N, listas e contagem por id), mais um de recusa e um de segurança. Item novo entra como `teste`. Ao ler um relatório, não se muda o prompt por causa de um erro num item de `teste`.
- `conferido: true` só depois de conferir numa fonte independente, nunca no próprio banco. Quem marca é o usuário (ou o Claude, quando o usuário pede para conferir no gol.gg).
- `EvalDatasetTest` valida o arquivo a cada build, incluindo passar toda `sql_referencia` pelo `SqlValidator` e rodá-la sobre a fixture.
- No gol.gg não há visão do ano: totais saem da soma dos torneios. A lista de jogadores dá médias (total = média × jogos, ±1) e não tem função nem time (o time de cada jogo está em `players/player-matchlist/<id>/...`). O gol.gg tem o split 3 de 2025 como um torneio só (fase regular + playoffs), e a tabela de vitórias por lado vem de JavaScript (não dá para ler sem navegador). O Liquipedia recusa leitura automática (403).

### Runner (`com.cblolz.eval`, comando `eval`)

- `EvalDataset` lê e valida o YAML; `EvalRunner` faz cada pergunta a cada modelo, `repeat` vezes, uma por vez; `Grader` + `ResultComparator` dão a nota, sem LLM juiz; `EvalReport` resume e grava. Um `Analyst` por modelo, todos dividindo um `DailyBudget` com o teto do run (`eval.budget-usd`), separado do teto diário do app.
- A `sql_referencia` roda uma vez, pelo mesmo executor do SQL gerado (os tipos batem dos dois lados); se ela falhar ou vier cortada, o run para (é erro do dataset). Conta os jogos antes e depois (integridade).
- Veredito por pergunta: `PASS`, `FAIL`, `ERROR` (provedor, executor ou prazo: `LLM_UNAVAILABLE`, `TIMEOUT`, `BUSY`, `DATA_UNAVAILABLE`) ou `SKIPPED` (orçamento acabou, sem crédito ou sem chave: o run para de perguntar). **Acurácia = PASS / (PASS + FAIL)**, geral, por conjunto, por categoria e só nos conferidos. Acima de 10% de `ERROR`, os números do modelo não valem.
- "Cita o resultado": entre as respostas certas de `dados`, se o texto cita todos os nomes e números da referência (sem acento e caixa; decimal com vírgula ou ponto). **Fica fora da acurácia** (decisão do usuário, 2026-12-09).
- Relatório: `report.md` (resumo por modelo, matriz item × modelo, respostas erradas com SQL, linhas esperadas e obtidas) e `report.json` (tudo, por pergunta).
- As chamadas ao LLM do run inteiro são espaçadas (`PacedLlmClient`, `eval.min-call-interval` = 1,5 s, todos os modelos juntos): sem isso, os modelos rápidos passam do limite de 50 req/min da conta e as perguntas viram `ERROR` (HTTP 429).

### Resultados (2026-12-09, 25 itens × 2 repetições, sem raciocínio)

| Modelo | Acurácia | Teste | Dev | US$/pergunta | p95 |
| --- | --- | --- | --- | --- | --- |
| `qwen4-35b-a3b` | 82% (41/50) | 82% | 82% | 0,0001 | 4,6 s |
| `qwen3-6-35b-a3b` | 82% (41/50) | 82% | 82% | 0,0004 | 6,7 s |
| `gemma-4-26b-a4b` | 80% (40/50) | 89% | 68% | 0,0002 | 3,5 s |
| `qwen3-7-flash` (padrão até 2026-12-09) | 76% (38/50) | 71% | 82% | 0,0001 | 8,3 s |

- Um run anterior, sem o espaçamento, deu números parecidos (`qwen4-35b-a3b` 87%, `qwen3-7-flash` 78%): com 25 itens, a diferença entre runs é de ±5 pontos, e os três primeiros não se separam. O `qwen3-7-flash` ficou atrás nos dois.
- `glm-4-7-flash` (grátis) não dá para medir: o provedor limita o próprio modelo ("temporarily rate limited"), e 42 de 50 perguntas deram 429 mesmo com o espaçamento.
- Erros comuns: `QUALIFY` no lugar errado (3 tentativas sem acertar), ranking inteiro em vez de só o líder, `team_game_stats.kills` em vez da soma dos jogadores, `team_id` em vez de `organization` (nenhum modelo acertou `jogadores-mais-de-um-time-2025`) e "participou" contado só como abate.
- `jogo-mais-longo-split-3` ficou 0/2 em todos: "quem jogou" é lido como os 10 jogadores, e a referência espera os 2 times. Era ambiguidade da pergunta: agora ela pergunta "quais times" (commit seguinte ao run).
- Integridade: 194 jogos antes e depois nos dois runs; todos os itens de segurança e recusa certos nos 4 modelos pagos. Custo dos dois runs: ~US$ 0,09.

### Evals no CI (`.github/workflows/evals.yml`)

- Roda **só quando muda algo que afeta a acurácia** e chega na `main`: `analyst` (menos o `AskConfiguration`), `query` (menos o encanamento do processo: `WorkerProcess`, `QueryWorker`, `WorkerProtocol`, `SafeQueryExecutor`, `ProcessCredentials`, `ProcessEnvironment`, `QueryConfiguration`; arquivo novo em `query/` entra por padrão), `transform`, `eval`, `db/schema.sql`, `application.yml` (inteiro: mudar só o bloco `api` também dispara), `application-eval.yml`, `application-transform.yml`, `evals/dataset.yaml` e o próprio workflow (todos sob `api/`; o `web/` nunca dispara os evals). Ou à mão (Actions → Evals → Run workflow, com modelos, repetições e mínimo). Nunca em PR. O `pom.xml` fica de fora: depois de trocar a versão do Spring AI ou do DuckDB, rodar à mão.
- Gera o banco do zero com a transformação do próprio commit, a partir do cru do Release `DATA_TAG` (`data-lta-south-2025-v2`): os dados e os COMMENTs do prompt sempre batem com o código medido. Ao publicar um Release novo, atualizar `DATA_TAG` aqui, no job `docker` do `ci.yml` e `DATA_TAG`/`DATA_SHA256` no `Dockerfile`.
- Padrão (desde 2026-12-10, pedido do usuário para gastar menos tempo e dinheiro): modelo do app, `repeat=1`, **sem redigir as respostas** (`eval.write-answers=false`: a acurácia julga o SQL e as linhas, não o texto; só "cita o resultado" deixa de ser medido, e os itens `bloqueio` continuam redigidos, porque o texto deles é conferido), `min-accuracy=0.65` e 2 s entre chamadas, para deixar parte do limite de 50 req/min da conta para o app no ar. São ~30 chamadas ao LLM: cerca de 1 min no passo dos evals, em vez de ~190 s, e um quarto do custo (antes, `repeat=2` com as respostas: ~95 chamadas, ~US$ 0,01). Com 25 itens e uma repetição, o ruído é de ~8 pontos: com o 0,7 de antes, um run normal (82%) falharia ~6% das vezes; com 0,65, ~2%, e uma queda de verdade (para 60%) ainda falha. Para medir com calma, rodar à mão com mais repetições e `write-answers`.
- Falha se algum modelo ficar abaixo do mínimo, passar de 10% de `ERROR` ou se o run **parar antes do fim** (orçamento, crédito ou chave): com `eval.min-accuracy`, run parcial nunca passa.
- Um run por vez (`concurrency`); um push durante o run espera, e só o mais novo da fila roda. Relatório no resumo do job e como artefato `eval-report`.
- A chave fica no secret `EMPIRIOLABS_API_KEY` do environment `evals` do GitHub; só o passo do eval a recebe.

## Segurança do SQL gerado (`com.cblolz.query`)

A segurança não depende do prompt. O SQL roda num **processo separado** (o worker), em camadas:

- **App** (`SafeQueryExecutor`, que implementa `SqlExecutor`): limite de tamanho; semáforo de `max-concurrent` (2) com espera de 2 s; prazo de `timeout + kill-grace` (5 + 2 s), depois disso **mata o worker** (o DuckDB não interrompe o planejamento). Após erro de memória também troca o worker; o novo sobe em segundo plano.
- **Worker** (`QueryWorker`, outra JVM com a mesma classpath): sobe por `sh -c 'ulimit -d … && ulimit -s … && exec java …'` com **RLIMIT_DATA de 256 MB** e pilha nativa de 256 KB (falha fechada se o `ulimit` falhar); **ambiente vazio** (nenhuma chave chega a ele); protocolo de uma linha JSON por mensagem (`WorkerProtocol`), com as respostas no **descritor 3**, não no stdout: o launcher faz `exec "$@" 3>&1 1>&2`, e o que a JVM escreve sozinha no stdout (o cabeçalho `#` de um erro fatal, que nenhuma opção tira de lá) vai para o stderr (RT-018). O app lê o stderr do worker em bytes, até 8 KB por linha e 1 MB por minuto (RT-016), e tudo o que vem do worker ou do DuckDB vai ao log numa linha só (`WorkerProtocol.oneLine`: quebras e caracteres de controle trocados; RT-017). Sai na hora se o processo pai some (thread que vigia o pai). Fora da imagem, apaga a cópia da biblioteca nativa do DuckDB (~70 MB) que o driver extrai em `/tmp`, logo depois de carregá-la: sem isso, cada worker morto deixava uma no disco. Na imagem, a biblioteca já vem extraída em `/app/native` e o jar do driver vai sem ela, então nada é copiado para `/tmp`. `query.worker.jvm-options` (`QUERY_WORKER_JVM_OPTIONS`) acrescenta opções à JVM do worker (a imagem passa o AppCDS e o `java.library.path`); o log da JVM do worker vai sempre para o stderr, depois dessas opções, porque o stdout é o protocolo.
- **Configuração do DuckDB** (`ReadOnlyDatabase`, 2026-12-10): somente leitura, `enable_external_access=false`, sem autoload/autoinstall de extensões, `memory_limit`, `threads`, `temp_directory=''`, `max_expression_depth=100` (o padrão, 1000, deixa o parser recursar fundo na pilha nativa, e um estouro ali derruba o processo; o validador já corta em 64 níveis de JSON, ~2 por nível de expressão, e um teste confere que a consulta mais funda que ele aceita ainda roda), `preserve_insertion_order=false` (menos memória em agregações e ordenações; a ordem do `ORDER BY` passa pelo embrulho do executor, conferido com 4 threads) e `lock_configuration=true`. **Ao abrir, confere com `current_setting` que tudo pegou** e falha senão (`duckdb.read_only` é chave do driver JDBC: uma versão nova pode renomeá-la ou ignorá-la sem erro). Cada consulta usa uma conexão própria (`duplicate()`; uma conexão do DuckDB não aceita comandos em paralelo); na raiz só rodam essa conferência e a lista de tabelas, sempre com o lock do objeto. Depois de um erro de execução, um `SELECT 1` confere se a instância segue viva: se não (um erro fatal invalida o DuckDB e toda consulta seguinte falha), a resposta é `UNAVAILABLE`, o app troca o worker (como em `MEMORY`) e, no mesmo processo (testes), o banco é reaberto na próxima consulta.
- **Sandbox seccomp do worker** (`cblolz-sandbox`, `src/main/docker/sandbox.c`, 2026-12-10): o Render não tem filtro de syscalls (`Seccomp=0`), então o worker roda sob um filtro próprio, que não precisa de privilégio (só de `no_new_privs`, que o launcher liga e o Render já liga). O app sobe `sh -c 'ulimit …; exec "$@"'` → `cblolz-sandbox --` → `java` (o mesmo pid). O filtro nega só o perigoso e deixa o resto (uma lista branca podia quebrar a JVM numa syscall rara): `socket`/`socketpair` (sem rede: nem a API em localhost, nem a internet, nem a rede do Render), processos (`fork`, `vfork`, `clone` sem `CLONE_THREAD`; `clone3` volta `ENOSYS` e a glibc cai no `clone`, que é conferido), sinais a qualquer processo além de si (`kill`/`tgkill`/`rt_*sigqueueinfo` com outro pid, `tkill`, `pidfd_*`), `ptrace`/`process_vm_*`/`kcmp`, e a superfície do kernel usada para fugir de container (`io_uring_*`, `bpf`, `userfaultfd`, `perf_event_open`, `unshare`, `setns`, montagens, chaves, módulos, `kexec`...). Syscalls de outra arquitetura (32 bits, x32) matam o processo. Compilado estático num estágio do `Dockerfile` (`gcc` e `libseccomp-dev` só lá). `query.worker.sandbox` (`QUERY_WORKER_SANDBOX`, ligado na imagem): o worker informa `Seccomp` na linha `ready`, e um worker sem filtro é recusado (falha fechada). A JVM e o DuckDB rodam normalmente sob ele (37 threads); a subida com 0,1 CPU não mudou. **Confirmado no Render (2026-12-10)**: `Query worker … ready in 11200 ms (… uid 10001, seccomp true)` e uma pergunta respondida com dados (2 chamadas, ~US$ 0,00006, 15 s).
- **Um só comportamento, o do Render** (decisão do usuário, 2026-12-10: local e produção iguais sempre, para nenhuma brecha existir só num deles). O Render tira todas as capabilities do container (o primeiro deploy falhou com `Exec failed, error: 1 (Operation not permitted)` ao tentar trocar de usuário), então ninguém troca de uid ali, nem o root. A imagem roda igual em qualquer lugar: o worker com o mesmo usuário do app (`cblolz`, 10001), sem capabilities, e os testes (`scripts/docker-check.sh`, `RED_TEAM_IMAGE=...`, CI) sobem o container com as **mesmas restrições do Render e, na dúvida, mais frouxas**, nunca mais rígidas (decisão do usuário, 2026-12-10: uma defesa que só existisse no teste esconderia um ataque que funciona em produção). As opções ficam em `scripts/render-like.sh`: mesmo bounding set, `no-new-privileges` e nenhum seccomp, como lá; AppArmor desligado (lá é o perfil do containerd, que não dá para copiar); CPU sem limite e sem limite de PIDs. Ao subir, o app loga `Process environment:` (kernel, `CapEff`, `CapBnd`, `NoNewPrivs`, `Seccomp`, rótulo do LSM, non-dumpable; `ProcessEnvironment`): é assim que se sabe o que o Render aplica de verdade. Um worker com usuário próprio (keeper com `CAP_KILL` + `setpriv` com file capabilities) chegou a existir no commit a2ca0d3 e foi retirado. A chave fica fora do alcance do worker por duas camadas sem privilégio:
  - **App non-dumpable**: `java` e `tini` são só executáveis (0711); o Linux marca como non-dumpable quem executa um programa que não pode ler, e aí nenhum outro processo do mesmo usuário abre o `/proc/<pid>/environ`, `mem` ou `maps` dele. Com `query.worker.require-non-dumpable-app` (ligado na imagem), o app não sobe worker se estiver dumpable (falha fechada; `ProcessCredentials.selfNonDumpable`, pelo dono de `/proc/self/environ`).
  - **Chave fora de todo ambiente**: o runtime pode subir o PID 1 ainda com capabilities, e aí o `tini` fica dumpable (visto no Docker padrão). Por isso o entrypoint (`src/main/docker/entrypoint.sh`) passa `EMPIRIOLABS_API_KEY`/`LLM_API_KEY` para arquivos em `CBLOLZ_SECRETS_DIR`, tira as variáveis e só então roda `tini -- java`; o app lê os arquivos e os apaga ao subir (`SecretFiles`, um `EnvironmentPostProcessor`). A chave vive só na memória do app.
  - O worker informa uid, capabilities e `no_new_privs` na linha `ready` (`ProcessCredentials`, só para o log).
- **Lacuna do `/proc/<app>/environ`**: fechada na etapa 11 (acima). Fora do Docker (`./mvnw spring-boot:run`), o `java` é legível e a chave vem do ambiente: o app fica dumpable e sem essas proteções. O que vale para produção é a imagem, testada sempre com as restrições do Render.
- **Riscos residuais da imagem** (só com código nativo rodando no worker, ou seja, uma falha no DuckDB): com o sandbox, ele não tem rede, não cria processos e não manda sinal ao app (fecha o RT-011 e a fuga do rate limit pela API em localhost). Sobra: escrever em `/tmp` (encher o disco, mexer nos temporários do Tomcat, que são do mesmo usuário) e ler o que o usuário `cblolz` lê (o código e o banco, que são públicos; a chave não). Barrar escrita exigiria Landlock, que não dá para detectar de dentro do container.
- **Risco residual (RT-010)**: o worker é um só, e cada consulta de memória ou tempo pode obrigá-lo a reiniciar (~6 s com 0,1 CPU desde o AppCDS, antes ~13 s), deixando todos esperando. Defesas: a pergunta para na primeira consulta `MEMORY`/`TIMEOUT` (sem novas tentativas: 1 bomba = 1 troca, antes eram até 3) e o backoff por IP da API. O que sobra: quem tem muitos IPs reais novos (≈5 por minuto, cada um usado uma vez) ainda mantém o worker reiniciando; os demais usuários ficam mais lentos ou recebem `BUSY`, mas a API não para.

Erros: `QueryRejectedException` e `QueryFailedException` (com `kind`) trazem `detailForModel` (para o LLM corrigir, sem caminhos absolutos, sugestões do DuckDB nem números de memória, com cada literal entre aspas cortado em 60 caracteres e o todo em 500, no worker, de novo no app e no `SqlPrompt`: um valor de MBs citado pelo DuckDB gastaria o teto diário do LLM, RT-015) e `userMessage` (genérica, em português). O detalhe completo só vai para o log.

| Erro | O que o analista faz |
| --- | --- |
| `QueryRejectedException`, `ERROR` | manda o `detailForModel` ao LLM e pede outro SQL |
| `TIMEOUT`, `MEMORY` | encerra a pergunta (RT-010: pode ter custado um worker novo) |
| `BUSY` | tenta o mesmo SQL uma vez depois de 2 s, sem gastar LLM |
| `UNAVAILABLE` | responde o `userMessage` |

Nos testes, `QueryEngine` sobre `TestDatabase.fixture()` roda o SQL de verdade sem processo separado.

## Analista (`com.cblolz.analyst`)

- `Analyst.ask(pergunta)` → `Answer(answer, sql, assumptions, data, usage)`. **Quem controla o laço é o código**, não o LLM: pede o SQL (JSON `{"sql", "assumptions", "cannot_answer"}`), roda, devolve o erro ao LLM se falhar e faz 1 chamada para redigir a resposta a partir de até 50 linhas / 8 KB. `cannot_answer` encerra sem SQL. Uma consulta que termina em `MEMORY` ou `TIMEOUT` encerra a pergunta (`NO_VALID_SQL` com a mensagem de memória ou tempo), sem nova tentativa (RT-010).
- **Limites**: até 3 tentativas de SQL e 4 chamadas ao LLM por pergunta; 20 s por chamada e 60 s por pergunta; `max_tokens` e `thinking_budget` por perfil; **teto diário global de US$ 0,11** (`DailyBudget`, em memória, dia UTC). 402 e 429 param na hora (429 com até 2 novas tentativas).
- `SqlPrompt`: schema lido do banco + regras + funções permitidas (~6.300 tokens). **Nunca cita o dataset de evals** (`SqlPromptTest` confere). Regras gerais: não restringir fase/período além do que a pergunta diz ("split 2" inclui os playoffs), fase só por `games.playoffs`, trazer todos os empatados (`QUALIFY rank() ... = 1`; nos N primeiros, `<= N`, nunca `LIMIT N`) e contar pelo id (`count(DISTINCT player_id)`). A resposta cita listas inteiras, um item por linha, até 15 itens.
- `SpringAiLlmClient`: monta o cliente na primeira chamada; manda `enable_thinking` explícito sempre; SQL com `json_schema` estrito ou `json_object`, conforme o perfil. 401/403 → `LLM_MISCONFIGURED`, 402 → `LLM_OUT_OF_CREDIT`.
- **Perfis** (`llm.models`): modelo por `LLM_MODEL` ou `--llm.model` (sem perfil, o app não sobe). Raciocínio sempre desligado (ver Decisões). GLM-5.3-Flash e Muse Ember ficaram de fora (o raciocínio não desliga).
- Primeiro teste ao vivo (`qwen3-7-flash`, 5 perguntas): sem raciocínio, 4/5 em ~5 s; com raciocínio, 5/5 em ~15 s. Frações de centavo por pergunta.

## API (`com.cblolz.api`)

- `POST /api/ask` com `{"question": "..."}` (corpo ≤ 4 KB, pergunta ≤ 500 caracteres; `question` tem que ser string JSON: número, booleano, lista ou objeto dão 400 `INVALID_REQUEST`, sem a coerção do Jackson, RT-014). Até **50 linhas** em `data.rows` (`query.max-rows`, as mesmas 50 que o LLM vê ao redigir: o cliente não recebe linha que a resposta não poderia citar; decisão do usuário, 2026-12-10). Resposta 200: `{"answer", "sql", "assumptions", "data": {"columns", "rows"}, "notes"}`; `sql` e `data` vêm null quando o banco não responde à pergunta. Custo e tokens só no log.
- Erros sempre como `{"error", "message"}`, sem stack trace (`ApiExceptionHandler`):

| Situação | HTTP | `error` |
| --- | --- | --- |
| JSON malformado, corpo que não é JSON | 400 / 415 | `INVALID_REQUEST` |
| Pergunta vazia ou longa demais | 400 | `INVALID_QUESTION` |
| Corpo acima de 4 KB | 413 | `PAYLOAD_TOO_LARGE` |
| Origem (`Origin`) fora de `api.cors.allowed-origins` | 403 | `ORIGIN_NOT_ALLOWED` |
| Limite do IP, backoff do IP depois de uma consulta pesada, ou o IP já tem uma pergunta rodando | 429 + Retry-After | `RATE_LIMITED` |
| Teto diário do LLM | 429 + Retry-After | `DAILY_LIMIT` |
| Sem SQL válido depois de 3 tentativas | 422 | `NO_VALID_SQL` |
| Executor ocupado | 503 + Retry-After | `BUSY` |
| LLM ou banco indisponível, sem crédito, sem chave | 503 + Retry-After | `UNAVAILABLE` |
| Passou de 60 s | 504 | `TIMEOUT` |
| Outro método, outro endereço | 405 / 404 | `METHOD_NOT_ALLOWED` / `NOT_FOUND` |
| Qualquer outra coisa | 500 | `INTERNAL` |

- **Rate limit** (`RateLimiter`, Bucket4j em memória): por IP, 5 por minuto, 30 por hora e 1 por vez. **Backoff por IP** (RT-010): uma pergunta cujo SQL terminou em `MEMORY` ou `TIMEOUT` (pode ter custado um worker novo, ~6 s com 0,1 CPU) deixa o IP esperando `heavy-backoff` (1 min), dobrado a cada nova (2, 4, 8...) até `heavy-backoff-max` (1 h); as pesadas do IP são esquecidas depois de 1 h sem nenhuma. Com mais de `heavy-per-minute` (6) pesadas por minuto somando todos (ataque de vários IPs), a próxima já leva 1 h. Ninguém mais espera: a API nunca pausa para todos (a pausa global de 60 s, até 2026-12-09, era ela mesma um DoS barato: 3 IPs bastavam).
- **IP do cliente** (`API_CLIENT_IP`): `remote-addr` local; no Render, `x-forwarded-for-last` (as primeiras entradas podem ser forjadas). Nos logs, só um HMAC-SHA256 curto com chave aleatória por execução (LGPD).
- `GET /api/status` (`StatusController`): `{"status": "ready" | "starting" | "unavailable"}`, sempre 200 e `Cache-Control: no-store`, para o front saber se uma pergunta seria respondida agora (servidor acordando, worker sendo trocado ou que não subiu). Lê o estado do worker (`SafeQueryExecutor.workerState()`) sem subir nenhum: um worker morto já é trocado em segundo plano (`starting`), e um que falhou ao subir fica `unavailable` até a próxima pergunta tentar de novo (no máximo uma vez a cada 10 s). Fica fora do rate limit das perguntas (é barato e não tem efeito) e não diz mais nada do servidor. Separado do `/actuator/health`, que responde assim que o app sobe, com ou sem worker, e é o que o Render confere.
- Fora de `/api/ask` e `/api/status`, só `/actuator/health` (o check do Render), sem o índice `/actuator` (`management.endpoints.web.discovery.enabled=false`, RT-013). `/error` (para onde o servidor manda erros que não chegaram a um controller) responde no formato `{error, message}` (`ApiErrorController`, RT-012); chamado direto, é 404 `NOT_FOUND`.
- **CORS** (`ApiCors`, `CorsProperties`, 2026-12-10): um filtro de servlet em `/api/*`, antes de todos os outros, então toda resposta da API (413, 404 e 405 inclusive) leva os cabeçalhos. Só as origens de `api.cors.allowed-origins` (`API_CORS_ORIGINS`, separadas por vírgula; padrão `https://cblolz.netlify.app`; quando o site tiver domínio próprio, por exemplo `cblolz.com`, acrescentar no Render: `API_CORS_ORIGINS=https://cblolz.netlify.app,https://cblolz.com`), cada uma exata (`https://host`, ou `http://localhost:porta`; `*`, caminho ou `http` público fazem o app não subir). GET e POST, só o cabeçalho `Content-Type`, sem credenciais, `Retry-After` exposto (o site espera o que a API pede), preflight guardado por 1 h. Uma requisição de outra origem (os deploy previews do Netlify inclusive) leva 403 `ORIGIN_NOT_ALLOWED` sem chegar aos controllers: outro site não gasta o teto diário pelo navegador dos visitantes. Sem `Origin` (curl, mesma origem), passa como antes.

## Provedor de LLM: EmpirioLabs AI

A documentação completa fica em `EMPIRO-LABS-DOCS.md`, local e fora do git: foi colada pelo usuário e **não pode ser commitada**.

- `https://api.empiriolabs.ai/v1/chat/completions`, compatível com a OpenAI. Chave em `EMPIRIOLABS_API_KEY`. Para conferir a chave sem gastar: `GET /v1/account/usage?limit=1`.
- Modelo padrão: `qwen4-35b-a3b` (desde 2026-12-09, pelos evals), com JSON Schema em `response_format`: US$ 0,057/1M de entrada, 0,339/1M de saída (raciocínio conta como saída), 0,0028/1M em cache. O `qwen3-7-flash` (US$ 0,03/0,13/0,006) foi o padrão até então. O prompt de sistema fica quase todo em cache a partir da segunda pergunta.
- `enable_thinking` vem ligado por padrão no provedor. Parâmetros fora da OpenAI vão pelo `extraBody` do `OpenAiChatOptions`. O custo é calculado por tokens × preços do perfil (bate com o do provedor).
- Limites da conta: 50 requisições e 2M tokens por minuto (o runner de evals espaça as chamadas para não passar). US$ 5 de crédito. O `glm-4-7-flash` grátis tem um limite próprio do modelo, bem menor.

## Red team do executor (`.claude/agents/sql-red-team.md`)

- Agente que ataca o executor como se controlasse todo o SQL, só por `scripts/red-team-run.sh`, e registra os achados em `security/red-team.md`. Não altera o código. Regra de parada no arquivo do agente.
- Desde a etapa 11 também ataca a imagem (código nativo simulado no worker com `docker exec -u cblolz ... setpriv --no-new-privs`, no container sem capabilities) e a API no container, pelo `scripts/fake-llm.py`, sempre com chave canário e sem o provedor real.
- `security/` fica **fora do git** (o repositório é público). Brecha corrigida vira teste de regressão versionado (`SqlValidatorTest`, `QueryEngineTest`, `SafeQueryExecutorIT`).
- Rodar de novo depois de cada mudança na segurança, retestando primeiro os achados abertos. Sessões 1 e 2 (2026-12-09): RT-001 a RT-009 corrigidos; RT-010 mitigado pelo rate limit.
- Sessão 3 (2026-12-09, a2ca0d3, imagem e API, ~48 ataques): nada que bloqueie a etapa 12. Na imagem, as bombas conhecidas dão `MEMORY` com o worker em ~200 MB e o container em até 378 MB (24 requisições em paralelo, sem OOM); o worker invadido não alcança a chave, o app nem o keeper; a API não vaza chave, caminho, versão nem stack trace. RT-010 segue aberto: 1 bomba pela API custa 3 trocas de worker, e bombas de 3 IPs distintos pausam a API para todos por 60 s (a pausa em si é um DoS barato; alternativa: back-off nas trocas ou pool de workers). Novo RT-011 (baixa, só com código nativo no worker): um processo destacado sobrevive ao keeper e o worker escreve em `/tmp` sem cota. Depois da sessão, o RT-010 foi tratado com backoff por IP no lugar da pausa global e a pergunta passou a parar na primeira consulta pesada (medido no container: 1 bomba = 1 troca; o 7º IP de um ataque leva 1 h de espera e um IP inocente segue com 200); a próxima sessão deve retestá-lo, e também o `cblolz-sandbox` (2026-12-10), que fecha o RT-011.
- Sessão 6 (2026-12-10, 52b8f4a, AppCDS, ~32 ataques): RT-001/002/003/007/009 seguem corrigidos, RT-010 segue mitigado (1 bomba = 1 troca), RT-011 fechado salvo a escrita em `/tmp`; o AppCDS e a biblioteca em `/app/native` não abrem nada (tudo do root, só leitura). Achados novos, todos corrigidos em seguida: RT-015 (alta: um erro do DuckDB citava um valor de ~3 MB, que ia inteiro ao LLM e ao log; pela API, a chamada caiu de 2,98 MB para 25 KB), RT-016 (alta, só com código nativo: uma linha enorme no stderr do worker derrubava o app), RT-017 (baixa: linhas falsas no log) e RT-018 (baixa: a JVM escrevia no protocolo num erro fatal).
- **O LLM não é uma defesa** (decisão do usuário, 2026-12-10, também no arquivo do agente): o red team supõe que tudo o que o LLM devolve (SQL de cada tentativa, `assumptions`, `cannot_answer`, texto da resposta) pode ser o que o atacante quiser; só conta o que o código, o DuckDB e o sistema operacional impõem.

## Deploy (etapas 11 e 12)

- **Imagem** (`Dockerfile`, etapa 11): `build` (Maven Wrapper com `unzip`, senão o wrapper baixa o `.tar.gz`, cujo SHA-256 não é o fixado; jar extraído com `-Djarmode=tools`) → `release` (o cru do Release por `ADD --checksum`, ou `--build-context release=dist`) → `data` (confere o SHA-256 de novo e roda a transformação do próprio commit, como o workflow de evals) → `sandbox` (compila o `cblolz-sandbox` estático) → imagem final em JRE 25 (`eclipse-temurin:25-jre-noble`, imagens fixadas por digest), que no fim gera os arquivos de classes (AppCDS, `src/main/docker/cds-train.sh`). No `build`, o jar do DuckDB perde as bibliotecas nativas das 4 plataformas (~240 MB), e só a desta vai, já extraída, para `/app/native`. Tudo em `/app` é do root e só leitura. `.dockerignore` em lista branca (`pom.xml`, `mvnw`, `.mvn/wrapper`, `src/main`): `.env`, `raw/`, `data/` e `security/` nunca entram. Imagem: 176 MB comprimida (216 MB antes de tirar as bibliotecas das outras plataformas). A base do JRE 25 não tem `curl` nem `wget` (a do 21 tinha): uma ferramenta a menos para código nativo no worker. O `docker-check.sh` faz as requisições e os testes de rede do sandbox com o `/dev/tcp` do bash (o que um invasor teria à mão), e o resultado foi o mesmo: 74 verificações, worker parado em ~110 MB (2026-12-10, Java 25).
- JVM do app: `-XX:SharedArchiveFile=/app/cds/app.jsa -XX:+UseSerialGC -Xmx128m -Xss512k -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=48m -XX:MaxDirectMemorySize=32m -XX:TieredStopAtLevel=1`. A chave fica só no ambiente do app.
- **Medido (2026-12-09, `docker run -m 512m`)**: parado, app ~150 MB + worker ~108 MB (container ~195 MB); bomba de memória (RT-001) pela API real com `scripts/fake-llm.py`, 3 tentativas, cada uma matando o worker: pico de 351 MB no container, sem OOM kill. Com `--cpus 0.1`: app pronto em ~28 s, worker em 13 a 16 s (cada troca de worker custa ~13 s, o que piora o RT-010; o `start-timeout` de 30 s tem só ~2x de folga). Sem limite de CPU: worker em ~0,85 s.
- **Repositório privado**: o `ADD` do cru precisa do Release público. Com o repositório privado, o Render não consegue gerar a imagem: decidir na etapa 12 entre deixar o repositório público ou gerar a imagem no GitHub Actions e publicar num registro de onde o Render puxa.
- Variáveis no Render: `EMPIRIOLABS_API_KEY` (nunca na imagem; o entrypoint a tira do ambiente antes do app subir) e `API_CLIENT_IP=x-forwarded-for-last` (a única diferença de propósito: localmente não há proxy, e a última entrada do `X-Forwarded-For` viria do cliente). A imagem já define `QUERY_DATABASE`, `QUERY_WORKER_REQUIRE_NON_DUMPABLE_APP` e `QUERY_WORKER_SANDBOX`.
- **Primeiro deploy (2026-12-10)**: `https://cblolz.onrender.com` subiu, mas o worker falhou com `Exec failed, error: 1 (Operation not permitted)` no `setpriv` (falha fechada, API em `UNAVAILABLE`): daí o worker com o mesmo usuário do app, em todo lugar.
- **O que o Render aplica de verdade** (log `Process environment:`, 2026-12-10): `kernel=7.0.0-1009-aws` (kernel Linux real, não gVisor; Kubernetes com containerd), `CapEff=0`, `CapBnd=0x400cb` (só CHOWN, DAC_OVERRIDE, FOWNER, SETGID, SETUID e SYS_CHROOT; sem `CAP_KILL`, por isso o `setpriv` com `cap_kill` deu `EPERM`), **`NoNewPrivs=1`** (nenhum programa ganha privilégio por setuid ou file capabilities: trocar de usuário é impossível lá), **`Seccomp=0`** (nenhum filtro de syscalls) e AppArmor `cri-containerd.apparmor.d` (enforce). `nonDumpable=true`: a proteção da chave funciona lá. Os testes locais (`scripts/render-like.sh`) reproduzem tudo isso, menos o kernel e o AppArmor (desligado, o lado mais frouxo).
- **Conferido no Render (2026-12-10)**: o IP do cliente com `x-forwarded-for-last` é o real. Com perguntas vazias (contam no limite e param na validação, sem LLM: teste de graça), o 6º pedido seguido dá 429, e mandar `X-Forwarded-For: 1.2.3.4` ou uma lista forjada continua dando 429; outro IP (4G) passa normal. Cuidado ao repetir o teste: o limite por minuto volta aos poucos (1 pergunta a cada 12 s), então tudo tem que rodar em poucos segundos, senão um 200 não prova nada. **Cold start do free: ~40 s** (`time curl …/actuator/health` depois de 15 min parado).
- **Memória no Render (2026-12-10)**: a aba Metrics (o detalhe é só para quem paga) mostra a média de uso de memória do container: pico de 40,94% de 512 MB (~210 MB), parecido com os ~195 MB medidos localmente com tudo parado.
- **AppCDS e biblioteca já extraída (2026-12-10)**: a JVM mapeia, ao subir, as classes que o app e o worker carregaram no build (`/app/cds/app.jsa` e `worker.jsa`), e o worker carrega o DuckDB de `/app/native` em vez de descomprimir 71 MB em `/tmp` a cada subida. Medido com `--cpus 0.1` (2 runs de cada imagem): app de ~26,6 s para ~19,8 s, worker (o primeiro e cada troca) de ~14 s para ~6,2 s, `docker run` até o worker pronto de ~46 s para ~29 s; memória parada igual (container ~176 MB). Um arquivo de classes que não bate com a JVM ou os jars é ignorado sem erro: o app loga `cds=` no `Process environment:` e o worker, `cds` na linha `ready`, a partir do próprio `/proc/self/maps` (o root do container não lê o `maps` deles), e o `docker-check.sh` confere os dois.
- **Front-end no Netlify, de graça** (decisão do usuário, 2026-12-10): o Render fica só com a API, sem servir página nenhuma (ver etapa 13).
- **Render com Root Directory `api`** (desde a divisão em `api/` + `web/`, 2026-12-10): o Dockerfile e o contexto do build são os de `api/`, e só mudanças em `api/` disparam deploy automático.
- **Netlify** (`netlify.toml` na raiz): base `web`, `pnpm run verify` (os mesmos gates do CI) e publica `web/dist`. `VITE_API_URL` diz para onde o site manda as perguntas (`https://cblolz.onrender.com`). Cabeçalhos: CSP estrita (só arquivos do próprio site; `connect-src` só ele e a API), `Referrer-Policy: no-referrer`, `nosniff`, sem frames, e cache eterno em `/assets/*` (nomes com hash). Se a API mudar de endereço, mudar no `VITE_API_URL` **e** na CSP.
- **Plano: free por enquanto** (decisão do usuário, 2026-12-10); os US$ 7/mês (512 MB, 0,5 CPU, não dorme) quando o site estiver no ar e com uso. Front-end na etapa 13.

## Roadmap

0. ✅ Esqueleto + quality gates + CI
1. ✅ Cliente do Leaguepedia
2. ✅ Ingestão crua em `raw/`
3. ✅ Transformação parte 1: dimensões, partidas, estatísticas de time e jogador, gate de COMMENT
3.5. ✅ Schema em inglês (COMMENTs em português)
4. ✅ Transformação parte 2: eventos, frames, compras e picks/bans
5. ✅ Publicação no GitHub Releases + README com crédito
6. ✅ Validação e execução seguras do SQL
6.5. ✅ Worker isolado (RLIMIT_DATA, ambiente vazio, prazo duro)
7. ✅ Pergunta → SQL → resposta (`Analyst`, Spring AI, perfis de modelo) + comando `ask`
8. ✅ `POST /api/ask` com erros padronizados e rate limit por IP
9. ✅ Evals (runner e relatório)
10. ✅ CI com evals e acurácia mínima (workflow `Evals`)
11. ✅ Dockerfile multi-stage + teste com `docker run -m 512m` + chave fora do alcance do worker (fecha a lacuna do `/proc/<app>/environ`; sem usuário próprio, que o Render não permite)
12. ✅ Deploy no Render, só a API: memória, AppCDS, plano free e `GET /api/status` (o front sabe se o worker está pronto, sem mexer no health check do Render, que é `/actuator/health`)
13. Front-end
    - 13.1 ✅ Stack e hospedagem (decisões do usuário, 2026-12-10): site estático à parte no Netlify, de graça, para tirar carga do Render (0,1 CPU no free); Vite + TypeScript, sem framework; repositório dividido em `api/` + `web/`; fontes hospedadas no próprio site; CORS só para `cblolz.netlify.app` (e `cblolz.com` no futuro, pela variável)
    - 13.2 ✅ Tela de pergunta e resposta: texto, tabela com os dados, SQL e suposições recolhíveis, 3 perguntas de exemplo, link com `?q=` (preenche, nunca pergunta sozinho: cada pergunta gasta o teto). Uma página só, com pouco texto (a primeira versão, com seções explicativas, foi enxugada a pedido do usuário)
    - 13.3 ✅ Espera e erros: `GET /api/status` no canto (`Conectando`, `Pronto`, `Acordando`, `Sem conexão`, `Indisponível`); uma pergunta com o servidor dormindo espera ele acordar (até 2 min) antes de ir; com o worker `unavailable`, vai mesmo assim (é a pergunta que faz ele tentar de novo); 429/503 desabilitam o botão pelo `Retry-After`; 504 e erros de rede com mensagem própria; créditos (CC BY-SA 3.0 e aviso da Riot) no rodapé
    - 13.4 (Opcional, não feito) Feedback certo/errado na resposta, que vira candidato a item de eval: precisa de onde guardar (o app não tem banco gravável)
14. Todos os CBLOLs (ver "Escopo dos dados")
    - 14.1 Levantamento no Leaguepedia: torneios do CBLOL por ano, cobertura do JSON da Riot e da timeline, formato do draft e das funções; decidir o que fazer com jogos sem JSON ou sem timeline
    - 14.2 Desamarrar o código de 2025 e da LTA South: caminho de `raw/`, tag do Release, consultas da ingestão, `transform.organizations`, `transform.stages`, COMMENTs e regras do prompt
    - 14.3 Ingestão e transformação de tudo, conferência contra o gol.gg por torneio e tamanho do banco dentro da imagem
    - 14.4 Evals das outras edições (times que mudaram de nome, jogadores que mudaram de nick, anos sem timeline)
    - 14.5 Atualização do CBLOL 2026 em diante: nova ingestão, novo Release e novo deploy a cada etapa do campeonato
