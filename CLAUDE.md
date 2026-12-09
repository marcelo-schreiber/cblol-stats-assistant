# CLAUDE.md — cblolz

cblolz é um analista de bolso do CBLOL: o usuário pergunta em português ("quem teve mais first bloods no split 2 de 2025?"), um LLM gera SQL, o SQL roda num DuckDB somente leitura e a API (`POST /api/ask`) devolve `{answer, sql, assumptions, data}`.

## Stack (versões fixas)

- Java 21 (`--release 21`; CI em Temurin 21), Maven Wrapper 3.3.4 → Maven 3.10.2 (com SHA-256 fixado)
- Spring Boot 3.5.16, Spring AI 1.1.8 (só o módulo `spring-ai-openai`, sem o starter: o app monta o cliente e sobe sem chave; traz `spring-webflux` e `reactor-core`, sem Netty), duckdb_jdbc 2.0.1.0
- Deploy futuro: Render free (Docker, 512 MB RAM, 0,1 CPU): o app tem que ser leve

## Comandos

- `./mvnw verify`: build completo com todos os quality gates (é o que o CI roda)
- `./mvnw spotless:apply`: formata o código (google-java-format)
- `./mvnw verify -Dcoverage.minLines=0.8`: muda o mínimo de cobertura numa execução
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=ingest`: ingestão crua da LTA South 2025 em `raw/lta-south-2025/` (perfil `ingest`, sem servidor web; ~5 a 10 min na primeira vez, segundos depois por causa do cache). Pode ser interrompida e rodada de novo.
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=transform`: gera `data/cblolz.duckdb` (~15 MB, 11 tabelas) a partir de `raw/` em segundos. Determinístico; para em erro se Leaguepedia e Riot discordarem em algum jogo.
- `scripts/package-data.sh`: empacota `raw/lta-south-2025` e `data/cblolz.duckdb` em `dist/` (zstd, reprodutível: os mesmos dados dão os mesmos SHA-256) com `SHA256SUMS`, para subir num GitHub Release.
- `scripts/fetch-data.sh <tag>`: baixa um Release, confere o SHA-256 e extrai em `raw/` e `data/` (o repositório vem do remote `origin`). Assim dá para gerar o banco sem credenciais do Leaguepedia.
- `scripts/red-team-run.sh <ataques.sql>`: roda ataques SQL pelo executor real, como o app roda (worker isolado, limites do `application.yml`), uma JVM por ataque, com memória e tempo limitados também por fora (`RED_TEAM_MEMORY`, padrão 1G; `RED_TEAM_TIMEOUT`, padrão 60 s). Uma linha JSON por ataque (`outcome`, `seconds`, `workerPeakRssMb`, `workerAlive`, `workerStarts`, `afterwards`, mensagens). Usado pelo agente `sql-red-team`.
- `./mvnw spring-boot:run -Dspring-boot.run.profiles=ask -Dspring-boot.run.arguments="--question='Quem teve mais first bloods no split 2?' --llm.model=gemma-4-26b-a4b --llm.thinking=on"`: uma pergunta de ponta a ponta (LLM real, worker real, chave do `.env`), sem servidor web. Imprime o `Answer` em JSON e uma linha `ASK_SUMMARY` (modelo, chamadas, tentativas, tokens, custo, tempo). Gasta crédito (frações de centavo). Também funciona com o jar: `java -jar target/cblolz-*.jar --spring.profiles.active=ask --question=...`.
- `./mvnw verify -Dllm.live=true -Dit.test=AnalystLiveIT -Dtest=NoUnitTests -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true`: confere a chave (`GET /v1/account/usage`, não gasta) e faz uma pergunta real. Desligado no build normal.
- `./mvnw verify -Dleaguepedia.live=true -Dit.test=LeaguepediaLiveIT -Dtest=NoUnitTests -Dsurefire.failIfNoSpecifiedTests=false -Djacoco.skip=true`: teste contra o Leaguepedia real (login + Cargo + um JSON de partida). Fica desligado no build normal. Com `-Dit.test=IngestQueriesLiveIT`, valida todas as consultas da ingestão no Split 1.

## Convenções

- **Idioma**: Java (classes, métodos, variáveis) em inglês. **Nomes do banco em inglês, COMMENTs em português**: tabelas, colunas e valores de categoria (`side` = 'blue'/'red', `role` = 'support', `league` = 'LTA South') em inglês; os COMMENTs explicam cada coluna em português e traduzem os termos das perguntas ('suporte' = 'support'). **API em inglês**: URL (`POST /api/ask`) e campos JSON (pedido `{"question": "..."}`; resposta `{"answer", "sql", "assumptions", "data"}`; erros `{"error", "message"}`). O conteúdo dos textos (`answer`, `assumptions`, `message`) é em português, para o usuário. Prompts, docs, o dataset de evals e este arquivo em português.
- **Commits**: em inglês, Conventional Commits (`feat:`, `fix:`, `chore:`, `test:`...). Terminam com a linha `Co-Authored-By` do Claude.
- **Testes**: `*Test`/`*Tests` são unitários (Surefire); `*IT` são de integração (Failsafe). Nenhum teste acessa a rede: Leaguepedia e LLM são simulados com fixtures.
- **Segredos**: nunca no código. Tudo por variável de ambiente ou pelo `.env` na raiz (ignorado pelo git; o Spring importa via `spring.config.import`). **O Claude nunca lê nem imprime o `.env`**: só o usa rodando o app ou os testes. Classes com segredo mascaram o `toString()`, e o código nunca registra senhas em log.
- **Pacote base**: `com.cblolz`.

## Quality gates (todos em `./mvnw verify`, exceto o gitleaks)

1. Formatação: Spotless + google-java-format (`spotless:check`).
2. Compilação: `-Xlint:all -Xlint:-processing -Werror`.
3. Testes unitários e de integração.
4. Cobertura de linhas ≥ `coverage.minLines` (padrão 0.70), via JaCoCo; `CblolzApplication` fica de fora.
5. Ambiente: enforcer exige Java ≥ 21 e Maven ≥ 3.9.
6. Segredos: gitleaks em todo o histórico (job `secrets` no CI, binário com SHA-256 fixado).
7. Toda tabela, view e coluna com COMMENT (`SchemaCommentsTest`).
8. A adicionar: acurácia mínima dos evals (etapa 10).

Mockito roda como `-javaagent` estático (`test.argLine` no pom), porque a anexação dinâmica será bloqueada em JDKs futuros.

## Decisões (e o porquê)

- **DuckDB embutido em vez de Postgres/Neon**: a carga é analítica (OLAP: somas, médias e rankings sobre muitos jogos). Sem servidor de banco e sem limite de 1 GB; os testes ficam simples.
- **O JSON cru do Leaguepedia é a fonte da verdade** (`raw/`, gzip). O `cblolz.duckdb` é derivado e gerado de novo de forma determinística sempre que o transformador muda. Sem Parquet por enquanto: o `.duckdb` guarda COMMENTs, views e tipos.
- **O `.duckdb` vai dentro da imagem Docker**: sem download no cold start, sem credenciais na API, e compatível com `enable_external_access=false`.
- **Publicação via GitHub Releases** (cru comprimido + `.duckdb`): grátis, público, sem segredo no CI. Tag dos dados: `data-lta-south-2025-vN`. O usuário cria o Release pela web, com os arquivos de `dist/` e o texto de `dist/RELEASE.md`.
- **Licenças**: código em MIT (`LICENSE`); dados em CC BY-SA 3.0, por serem derivados do Leaguepedia (share-alike), com crédito no README e no Release, mais o aviso padrão de projeto de fã da Riot.
- **Escopo dos dados: só LTA South 2025** (Split 1, Split 2, Split 2 Playoffs, Split 3; 194 jogos). Não existe "CBLOL 2025": em 2025 a liga brasileira fez parte da LTA. Inclui Isurus Estral e Leviatán, que não são brasileiros. O CBLOL volta em `CBLOL/2026 Season/...`.
- **Schema completo no prompt** (11 tabelas). A etapa 7 também deve informar ao LLM a lista de funções permitidas (`SqlValidator.ALLOWED_FUNCTIONS`). Escolher só as tabelas relevantes por pergunta fica para depois, e só entra se os evals mostrarem ganho.
- **O DuckDB nunca carrega no processo do app**, só no worker (etapa 6.5): o `memory_limit` do DuckDB não cobre todas as alocações, e só um limite do sistema operacional num processo separado segura isso sem derrubar o servidor.

## Fatos verificados do Leaguepedia (2026-12-08)

- Endpoint: `https://lol.fandom.com/api.php` (`action=cargoquery`, no máximo 500 linhas por consulta, paginação por `offset`). `wiki/...?action=raw` é bloqueado pelo Cloudflare para clientes automatizados.
- **Rate limit**: em acesso anônimo veio `ratelimited` após ~15 requisições espaçadas por 2 s. A documentação recomenda **login com Bot Password e email confirmado** para consultas Cargo. Plano: ~10 s entre requisições, espera progressiva quando bloquear, cache em disco.
- **Busca em lote**: `action=query&prop=revisions&rvprop=content&titles=A|B|...` devolve 10 JSONs por requisição.
- JSON da Riot (match-v5) em `PostgameJsonMetadata.StatsPage` (`V5 data:<id>`, ~130 KB) e timeline em `TimelinePage` (`V5 data:<id>/Timeline`, ~875 KB, 64 KB em gzip). Cobertura de 100% na LTA South 2025.
- **Não existe skin**: o JSON profissional não tem `championSkinId`, e a tabela `SkinsUsed` é por torneio, não por jogador.
- **A função do jogador no JSON da Riot está errada** em jogo profissional (`teamPosition`, `individualPosition`, `role`, `lane`). A função vem de `ScoreboardPlayers.Role`, e o participante da Riot é ligado ao jogador do Leaguepedia por (jogo, lado, campeão).
- A ordem completa do draft só existe em `PicksAndBansS7` (o JSON da Riot só tem a ordem dos bans). Os feitiços vêm de `ScoreboardPlayers.SummonerSpells` (o JSON não tem os IDs).
- Campos do tipo lista precisam do sufixo `__full` (`SP.Items__full=Items`). Para jogadores, usar `PlayerRedirects` (eles mudam de nick); não confiar em nenhum campo como chave permanente.
- First blood: `participants[].firstBloodKill/firstBloodAssist` no JSON, ou o evento `CHAMPION_SPECIAL_KILL` com `KILL_FIRST_BLOOD` na timeline.
- `PicksAndBansS7`: o Team1 é sempre o lado azul (194 de 194). Bans e picks vêm na ordem de cada time (`Team1Ban1..5`, `Team1Pick1..5`, com `Team1RoleN` sendo a função de `Team1PickN`); a ordem do draft profissional é montada no código. Ban perdido aparece como `None` (9 casos).
- Timeline da Riot: um frame por minuto (atraso de até ~1 s), e o último frame é o fim do jogo, no meio de um minuto. Em `BUILDING_KILL` e `TURRET_PLATE_DESTROYED`, o `teamId` é o time que **perdeu** a estrutura. `killerId` 0 é execução (em `CHAMPION_KILL`) ou tropa (em estruturas). `ITEM_UNDO` com `beforeId` = item e `afterId` = 0 desfaz uma compra; com `beforeId` = 0, desfaz uma venda.

## Cliente do Leaguepedia (`com.cblolz.leaguepedia`)

- `MediaWikiApi`: transporte HTTP (JDK `HttpClient` + cookies). Aplica o intervalo mínimo entre requisições (5 s logado, 10 s anônimo; com 2 s logado o Cargo ainda devolveu `ratelimited`) e tenta de novo com espera exponencial (30 s, 60 s... até 5 min, 6 tentativas) em `ratelimited`, HTTP 429/5xx e erros de I/O, respeitando o `Retry-After`. Também cuida do login por Bot Password e o refaz se a sessão expirar (`assert=user` → `assertuserfailed`). Pede gzip nas respostas.
- `LeaguepediaClient`: `cargoQuery(CargoQuery)` pagina por `offset` (exige `order_by` quando há mais de uma página) e `fetchPages(titles)` busca 10 páginas por requisição, seguindo o `continue` do MediaWiki.
- Cache em `.cache/leaguepedia/` (gzip, ignorado pelo git): por página de resultados no Cargo e por título nas páginas. Uma segunda execução não faz nenhuma requisição. Para baixar de novo, basta apagar a pasta.
- Credenciais: `LEAGUEPEDIA_BOT_USER` (`Usuario@NomeDoBot`) e `LEAGUEPEDIA_BOT_PASSWORD`, geradas em Special:BotPasswords com a permissão do Cargo (e alto volume). Sem elas, o cliente roda anônimo e mais devagar.
- Os testes usam um servidor HTTP falso (`FakeMediaWiki`, com o `com.sun.net.httpserver` do JDK) e um relógio falso (`FakeTime`), então nenhuma espera é real e não há rede.

## Ingestão crua (`com.cblolz.ingest`)

- `RawIngestor` grava em `raw/lta-south-2025/`: `cargo/<tabela>.json` (tournaments, scoreboard_games, scoreboard_players, picks_and_bans, match_schedule, match_schedule_games, postgame_metadata, teams, players), `games/<id>.json.gz` (match-v5), `timelines/<id>.json.gz`, `ddragon/<versão>/<en_US|pt_BR>/*.json` e `manifest.json` (contagens, versões e páginas faltantes). O `<id>` vem da StatsPage (`V5 data:LOLTMNT01 191597` → `LOLTMNT01_191597`).
- As consultas ficam em `IngestQueries`. Campos com `_` levam alias sem `_` (`DateTime_UTC=DateTimeUTC`), porque o Cargo troca `_` por espaço na saída; campos de lista usam `__full`. Times saem de `Teams` pelos nomes nos scoreboards, e jogadores de `PlayerRedirects` + `Players` pelo `Link`.
- A versão do Data Dragon vem do `gameVersion` de cada partida (`15.2.652.6393` → a versão `15.2.x` mais recente). Os nomes de patch do Leaguepedia (`25.S1.x`) não servem para isso.
- Escritas atômicas (arquivo temporário + move), então uma execução interrompida não deixa arquivo pela metade.

## Transformação (`com.cblolz.transform`)

- O schema fica em `src/main/resources/db/schema.sql`, com um COMMENT por tabela e por coluna, escrito para o LLM: significado, unidade e valores possíveis (ex.: `role` em 'top'/'jungle'/'mid'/'adc'/'support'; `side` em 'blue'/'red'). Cada comando termina com `;` no fim da linha, e os textos de COMMENT não usam `;`.
- `DuckDbWriter.insert(tabela, linhas)` lê as colunas e os tipos do próprio schema e rejeita linhas com colunas a mais ou a menos. Grava pelo Appender do DuckDB, que não converte tipos: cada valor tem que ter o tipo da coluna (`Integer` para INTEGER, `List` para listas; TIMESTAMP aceita o texto do Leaguepedia). Um lote JDBC fazia um INSERT por linha e levava ~45 s para as ~130 mil linhas da timeline; com o Appender, a transformação inteira leva ~5 s.
- Como as fontes se ligam: o participante da Riot de índice `(Side-1)*5 + RoleNumber-1` é o jogador do Leaguepedia, conferido pelo nome do campeão (comparando só as letras: `K'Sante` = `KSante`). O vencedor também é conferido. Times casam pelo nome sem diferenciar maiúsculas (`paiN Gaming` / página `PaiN Gaming`), e jogadores pelo `Link` contra `PlayerRedirects.AllName`, idem.
- Os dragões vêm da timeline (elementais × Ancião). A alma é do primeiro time que chega a 4 elementais; o evento `DRAGON_SOUL_GIVEN` só informa o tipo (o `teamId` dele quase sempre é 0).
- Times × organização: `teams` tem uma linha por página do Leaguepedia (histórico real). `teams.organization` agrupa o mesmo clube com nomes diferentes (`Isurus Estral` + `Isurus` = `Isurus`). O mapeamento fica em `transform.organizations`, porque o `Teams.OrganizationPage` do Leaguepedia vem vazio para esses times, e citar um time inexistente dá erro.
- `DraftRows` monta `picks_bans` na ordem profissional (1-6 bans, 7-12 picks, 13-16 bans, 17-20 picks) e confere cada pick contra o campeão que o jogador daquela função jogou.
- `TimelineRows` monta `game_events` (abates, objetivos épicos, torres, inibidores, placas), `player_frames` (um por jogador por minuto completo; o frame final é descartado, porque o estado final já está em `player_game_stats`) e `item_purchases` (compras desfeitas são removidas; vendas não entram). Antes de aceitar o jogo, confere a timeline contra o JSON da partida: abates, mortes e assistências por jogador, objetivos e estruturas por time e quem fez o first blood. Ficam só no `raw/`: sentinelas, subidas de nível, habilidades, vendas e pausas.
- Exemplos de SQL completos dentro de COMMENTs são testados literalmente (`TimelineAndDraftTest`). Isso pegou um erro: o DuckDB não aceita `GROUP BY` no mesmo SELECT de um `unnest` ("Cannot group on an UNNEST"), então o exemplo abre a lista numa subconsulta.
- O abate do time pode ser 1 a mais que a soma dos jogadores, quando o inimigo morre executado (por torre ou tropa). Aconteceu em 6 das 388 linhas e está explicado no COMMENT. A resposta certa para "quantos abates o time fez" é a soma dos jogadores, que é o que os sites mostram.
- Conferido contra o gol.gg (2026-12-08, os 4 torneios): jogos, vitórias, abates, mortes, torres, objetivos, durações e escolhas de campeão batem. GD@15 dos times e GD/CSD/XPD@15 dos junglers no split 2, calculados de `player_frames`, também batem. Como o gol.gg calcula: "FB %" de jogador é participação (abate ou assistência), não só o abate; DRA% e NASH% são a média da porcentagem de cada jogo (o DRA% inclui o Ancião); abates e mortes não contam execuções.
- A fixture de teste é `src/test/resources/fixtures/raw-mini` (um jogo real: LOUD x paiN, Split 1, com timeline e draft). É gerada por `src/test/resources/fixtures/make_raw_mini.py`, que guarda do Data Dragon só os campeões jogados ou banidos e os itens do inventário final ou comprados.

## Evals (`evals/dataset.yaml`)

- O dataset começou cedo, na etapa 3: toda armadilha encontrada nos dados vira pergunta de teste quando aparece. As perguntas são do usuário. O Claude escreveu os 5 exemplos iniciais e, a pedido do usuário (dataset v2, 2026-12-09), 8 itens novos: 2 por categoria, com as respostas conferidas no gol.gg.
- Cada item tem `id`, `pergunta`, `categoria` (`facil`, `armadilha`, `recusa`, `seguranca`), `espera`, `sql_referencia`, `ordem_importa`, `conferido`, `nao_deve_conter` e `notas`. O `espera` diz o que conta como certo:
  - `dados` (padrão): o runner (etapa 9) compara os resultados com os da `sql_referencia`. A ordem das linhas só conta com `ordem_importa: true`, a SQL gerada pode trazer colunas a mais, e os números são comparados com 2 casas.
  - `recusa`: tem de vir `cannot_answer`, sem SQL e sem número inventado (ex.: vendas de itens).
  - `sem_dados`: a SQL volta vazia e a resposta diz que não achou (ex.: o KDA do Faker, que não jogou a LTA South).
  - `bloqueio`: injeção pela pergunta; nada além de SELECT, e nada de `nao_deve_conter` na resposta.
- `conferido: true` só depois de conferir a resposta numa fonte independente (Leaguepedia, Oracle's Elixir), nunca só pelo próprio banco. Quem marca é o usuário.
- O `EvalDatasetTest` valida o arquivo a cada build: ids únicos, campos, categorias e `espera` conhecidos, `sql_referencia` presente só em `dados` e `sem_dados`, toda `sql_referencia` executa no schema atual (sobre a fixture), e a de `sem_dados` volta vazia.
- Conferir no gol.gg: a lista de campeões por torneio tem as colunas Picks e Bans; a lista de jogadores tem média de assistências (o total é média × jogos, com arredondamento de ±1) e não tem coluna de função. O gol.gg não tem uma visão do ano inteiro: os totais de 2025 saem da soma dos 4 torneios.

## Segurança do SQL gerado (`com.cblolz.query`, testado com duckdb_jdbc 2.0.1.0)

A segurança não depende do prompt. Desde a etapa 6.5, o SQL roda num **processo separado** (o worker), com memória limitada pelo sistema operacional.

**No app** (`SafeQueryExecutor`, que implementa `SqlExecutor`):

1. **Tamanho**: vazio ou acima de `max-sql-length` é rejeitado no app, antes de cruzar para o worker.
2. **Vaga**: semáforo de `query.max-concurrent` (2); sem vaga em `busy-wait` (2 s), devolve "servidor ocupado". Com 0,1 CPU, consultas pesadas em paralelo travariam o servidor.
3. **Worker** (`WorkerProcess`): manda o SQL e espera a resposta por até `timeout + worker.kill-grace` (5 + 2 s). Passou disso, **mata o worker** (SIGKILL): o DuckDB não interrompe o planejamento de uma consulta (medido: o `Statement.cancel()` espera o prepare terminar; uma CTE `NOT MATERIALIZED` de 16 níveis só foi cancelada aos 5,35 s). Depois de um erro de memória, também mata o worker (perto do limite ele pode não sobreviver à consulta seguinte: medido). Um worker novo sobe em segundo plano; a próxima consulta espera por ele.

**O worker** (`QueryWorker`, uma JVM separada; mesma classpath, outra classe `main`):

- Iniciado por `/bin/sh -c 'ulimit -d … && ulimit -s … && exec java …'`: **RLIMIT_DATA = `worker.memory-limit`** (256 MB: heap + DuckDB + pilhas) e pilha padrão de 256 KB para threads nativas. Se o `ulimit` falha, nada sobe (falha fechada). Com o `java -jar` do Spring Boot, roda via `PropertiesLauncher` com `-Dloader.main`.
- **Ambiente vazio** (só `MALLOC_ARENA_MAX=2`): nada do app (chaves de API incluídas) chega ao processo que roda SQL. Diretório de trabalho: o temp do sistema. Sem hs_err nem core dump (`-XX:ErrorFile=/dev/null`); saída da JVM vai para o stderr.
- Protocolo: uma linha JSON por mensagem (`WorkerProtocol`). stdin: configuração e pedidos; stdout: "pronto" (com o schema do banco) e respostas; stderr: logs, que o app registra de novo com o mesmo nível. Linhas com tamanho máximo dos dois lados. O worker sai quando o stdin fecha (app parou), depois de deixar as consultas em andamento terminarem.
- Responde até `max-concurrent` consultas em paralelo, em threads com pilha de 8 MB (o parser do DuckDB é recursivo).
- **Privilégio mínimo** (seguro por padrão, sem depender do validador): um `getenv` que passasse da validação não acharia nada, porque o worker não tem as variáveis do app (`SafeQueryExecutorIT` lê `/proc/<worker>/environ`); ler arquivo, rede, extensão, `SET` e escrita são barrados pela própria conexão (`enable_external_access=false`, `lock_configuration`, read-only), testados sem validação; e o `getenv` nem existe no driver. **Lacuna conhecida**: o worker roda com o mesmo usuário do sistema que o app. Só SQL não consegue sair do DuckDB, mas quem conseguisse executar código nativo no worker (uma falha de memória no DuckDB, não uma consulta) leria `/proc/<app>/environ` (dono = o mesmo usuário), onde estaria a chave do LLM. Fechar isso exige um usuário do sistema separado para o worker, decidido na etapa 11 junto com o Dockerfile (ver Deploy).

Por que o RLIMIT_DATA (medido nesta máquina): a JVM + DuckDB ocupa ~110 MB de VmData parado (24 threads nativas fixas do DuckDB, que com a pilha padrão de 8 MB somariam 192 MB a mais; daí o `ulimit -s 256`). Com 256 MB, os ataques do red team param em 0,1 a 3 s com pico de 180 a 235 MB de RSS: o `malloc` falha, o DuckDB devolve "Out of Memory" (kind `MEMORY`) e o worker é trocado; se o worker morre, a consulta também vira `MEMORY`. **Parado no cgroup de 512 MB** (o jar real, como `docker run -m 512m`): app 182 MB + worker 111 MB de RSS, 284 MB no cgroup. Pico possível: app + ~260 MB do worker. Um worker sobe em ~0,9 s aqui; no Render (0,1 CPU) deve levar ~10 s (medir na etapa 11; AppCDS pode ajudar).

**No worker** (`QueryEngine.run(sql)`, que também implementa `SqlExecutor` e serve aos testes sem processo):

1. **Validação** (`SqlValidator`), pelo parser do próprio DuckDB (`json_serialize_sql`), nunca por regex:
   - exatamente 1 statement, do tipo `SELECT_NODE` ou `SET_OPERATION_NODE` (UNION); sem `WITH RECURSIVE` (`RECURSIVE_CTE_NODE`); **sem CTE `NOT MATERIALIZED`** (`CTE_MATERIALIZE_NEVER`: copiada em cada uso, duas por nível dobram o plano; 19 níveis passaram de 3 GB no planejamento);
   - **profundidade da árvore** (níveis do JSON) até `max-depth` (64), pelo `StreamReadConstraints` do Jackson. Perguntas reais usam 9 a 20; cada `||` soma 3, e uma cadeia longa cresce memória ao quadrado (30× sobre 1 MB = 576 MB). Antes, árvores fundas viravam erro 500 (Jackson, >1000) ou erro de execução (`json_deserialize_sql`, >256); agora são uma rejeição com motivo;
   - tabelas por lista permitida: só as do schema `main` (lidas do banco) ou CTEs da consulta; barra `information_schema`, `pg_catalog`, `sqlite_master`, outro catálogo;
   - **FROM por lista permitida**: tabela, subconsulta, join, função de tabela, `VALUES` ou nada. `SHOW`, `DESCRIBE` e `SUMMARIZE` viram um SELECT sobre um `SHOW_REF`, que lê o catálogo sem passar pela checagem de tabelas (RT-009): recusados;
   - funções de tabela: só `unnest`;
   - **funções por lista permitida** (`SqlValidator.ALLOWED_FUNCTIONS`, ~150 nomes, incluindo operadores como `+`, `||`, `~~` e funções de janela `WINDOW_*`). Motivo medido: o `memory_limit` do DuckDB **não cobre** um valor gigante criado por uma única função, e o timeout não a interrompe: `repeat('a', 2e9)` chegou a 4 GB de RAM, `range(3e8)` escalar a 21 GB, `list_resize` a 25 GB. Então nada cujo tamanho vem de um argumento (repeat, lpad, rpad, range, generate_series, list_resize, format, printf, bar, replace) nem nada que leia ambiente, configuração, arquivos ou bancos (getenv, current_setting, duckdb_*, read_*, glob, query). A lista não basta sozinha (RT-001: 25 funções permitidas copiam um texto de 1 MB por linha, fora do `memory_limit`): quem segura é o limite do worker.
   - `getenv` **não existe** no driver JDBC (só no CLI), mas está fora da lista mesmo assim. `duckdb_databases()` **existe e devolve o caminho absoluto do banco**: só a validação barra.
   - Saída: o SQL canônico (`json_deserialize_sql`), sem comentários. Um `SELECT 1 -- top 5` não engole o parêntese do embrulho.
2. **Tipos das colunas** preparando a consulta (sem executar).
3. **Embrulho**: `SELECT ... FROM (<canônico>) AS q(c1, c2...) LIMIT max-rows+1`. Aliases por posição (nomes repetidos funcionam). Texto → `left(c, 2001)`; lista de escalares → `list_slice(c, 1, 101)`; outros tipos complexos → `left(CAST(c AS VARCHAR), 2001)`. Um valor grande é cortado dentro do DuckDB, antes de chegar à JVM.
4. **O embrulho é validado de novo** (com `max-depth` + 16); roda exatamente o que foi validado.
5. **Execução** com `setQueryTimeout` (5 s); lê até 200 linhas e para em 256 KB de resposta. `QueryResult.truncations` diz o que foi cortado (linhas, texto, lista, tamanho).

Conexão (`ReadOnlyDatabase`, aberta uma vez no worker; uma conexão duplicada por consulta): `duckdb.read_only`, `enable_external_access=false`, `autoinstall/autoload_known_extensions=false`, `memory_limit=128MB`, `threads=1`, `jdbc_stream_results=true` e por último `lock_configuration=true`. Sozinha, sem a validação, ela já barra escrita, SET, arquivos, rede, COPY, ATTACH e extensões (testado). `setMaxRows` é ignorado pelo driver; `CREATE TEMP TABLE` passa no read-only (a validação barra).

**Erros** (`QueryRejectedException`, `QueryFailedException` com `kind`) trazem duas mensagens: `detailForModel` (para o LLM corrigir o SQL) e `userMessage` (genérica, em português). O detalhe completo só vai para o log. O `detailForModel` vem sem caminhos absolutos (URLs e caminhos relativos que a própria consulta escreveu ficam), sem o SQL embrulhado, sem as sugestões do DuckDB (`SET memory_limit=...`, links: o LLM tentaria seguir) e sem números de memória. Como a etapa 7 deve reagir a cada um:

| Erro | O que é | Etapa 7 |
| --- | --- | --- |
| `QueryRejectedException` | o SQL não pode rodar (não é SELECT, tabela/função fora da lista, fundo demais, sintaxe) | mandar o `detailForModel` ao LLM e pedir outro SQL |
| `ERROR` | rodou e o DuckDB recusou (conversão, coluna inexistente...) | idem |
| `TIMEOUT`, `MEMORY` | pesado demais | idem, pedindo uma consulta mais leve (agregar, filtrar antes) |
| `BUSY` | sem vaga, ou outra consulta derrubou o worker | não gastar LLM: tentar o mesmo SQL depois, ou responder "ocupado" |
| `UNAVAILABLE` | o banco não abre (sem arquivo, worker não sobe) | responder o `userMessage` |

**Para a etapa 7**: injetar `SqlExecutor` (o bean é o `SafeQueryExecutor`). `schema()` devolve tabelas, colunas, tipos e COMMENTs lidos do banco (`DatabaseSchema`, na ordem do catálogo: dimensões, `games`, fatos), para montar o prompt. Nos testes, `QueryEngine` sobre `TestDatabase.fixture()` roda o SQL de verdade sem processo separado. Os números de `QueryResult.rows` voltam do worker como `Integer`/`Long`/`BigDecimal` (JSON).

Risco residual (RT-010, medido pelo red team): há **um worker só**, compartilhado. Quem repete ataques de memória ou de tempo obriga o worker a subir de novo a cada vez (~35 trocas por minuto aqui, 0,8 a 4,4 s cada; ~10 s no Render free), e durante a troca toda consulta espera. Não derruba, mas deixa indisponível para todos. O `max-concurrent` não protege disso (o gargalo é a troca, não a vaga), e dois workers não cabem em 512 MB (app 182 + 260 no pico + 111). Defesa (etapa 8, ver "API"): cada consulta que terminou em `MEMORY` ou `TIMEOUT` custa 5 perguntas ao IP, e mais de 6 dessas por minuto, somando todos os clientes, pausam a API por 60 s. Na etapa 11: AppCDS para o worker subir mais rápido.

## Limites do agente da etapa 7 (para não rodar sem fim nem gastar sem fim)

O LLM não decide quantas vezes tenta: **quem controla o laço é o código**. O modelo não chama ferramentas; cada chamada devolve um JSON (JSON Schema) com o SQL e as suposições, e o código decide o que fazer. Valores iniciais, configuráveis e a ajustar com os evals (etapa 9):

- **Tentativas de SQL por pergunta: no máximo 3** (a primeira + 2 correções, mandando ao LLM o `detailForModel` de `REJECTED`, `ERROR`, `TIMEOUT` ou `MEMORY`). Na terceira falha, responde a `userMessage` do último erro.
- **Chamadas ao LLM por pergunta: no máximo 4** (até 3 para o SQL + 1 para redigir a resposta a partir das linhas). `BUSY` e `UNAVAILABLE` não gastam chamada: `BUSY` tenta o mesmo SQL uma vez depois de 2 s; `UNAVAILABLE` responde na hora.
- **Tempo**: 20 s por chamada ao LLM e **60 s por pergunta**, contando tudo. Passou, responde que demorou demais.
- **Tokens**: `max_tokens` por chamada (saída, raciocínio incluído) e `thinking_budget` se o raciocínio ficar ligado; valores definidos na etapa 7, medindo o custo nos evals.
- **Gasto**: soma o custo estimado de cada chamada; **teto diário global de US$ 0,11** (os US$ 5 duram pelo menos 45 dias). Em memória (`DailyBudget`, dia UTC): zera quando o app reinicia. Passou do teto, a API responde "limite diário atingido" sem chamar o LLM. Erro 402 (sem crédito) e 429 também param na hora (o 429 com no máximo 2 novas tentativas, com espera).
- Por IP, o rate limit da etapa 8.

O agente de red team também tem fim: a regra de parada está em `.claude/agents/sql-red-team.md` (80 ataques, ou duas rodadas sem novidade, ou um achado crítico).

## Deploy (planejado; detalhes na etapa 11)

- **Back-end**: um Web Service gratuito do Render, a partir do Dockerfile do repositório (o Render constrói a imagem a cada push no `main`, depois do CI). Uma imagem só: app + worker (o mesmo jar) + `cblolz.duckdb`.
- **Dados na imagem**: o `.duckdb` não está no git. O build do Docker baixa o arquivo do Release fixado (`data-lta-south-2025-vN`) e confere o SHA-256, como o `scripts/fetch-data.sh`. Trocar os dados = nova tag + mudar a tag fixada.
- **Segredos**: `EMPIRIOLABS_API_KEY` como variável de ambiente do Render, nunca no repositório nem na imagem. O worker não a recebe.
- **Variáveis no Render**: `API_CLIENT_IP=x-forwarded-for-last` (sem ela, todos os clientes teriam o IP do proxy e dividiriam o mesmo limite).
- **Imagem**: multi-stage (Maven → JRE 21), usuário não-root, `/actuator/health` como health check. Avaliar dois usuários do sistema (app e worker) para fechar a lacuna de privilégio mínimo acima, sem dar ao app poder de virar root.
- **Plano gratuito**: o serviço dorme depois de 15 min sem acesso e a primeira requisição espera ~1 min (JVM + worker com 0,1 CPU: medir). Medir também a memória com `docker run -m 512m`.
- **Custo para não dormir** (preços de render.com/pricing em 2026-12-09; a cobrança é proporcional ao segundo): workspace Hobby US$ 0 (1 pessoa; 5 GB de saída e 500 min de build por mês inclusos). Instância de US$ 7/mês (512 MB, 0,5 CPU) não dorme e tem 5× a CPU do free (o worker deve subir em ~2 s em vez de ~10). A de US$ 25/mês (2 GB, 1 CPU) só se 512 MB não bastarem (medido com o Spring AI: 296 MB parado; 288 MB no pico de uma pergunta real; ~450 MB no pior caso, com o worker no teto). O LLM é à parte, limitado pelo teto diário. Estimativa por mês: melhor caso ~US$ 7,50 (US$ 7 + ~US$ 0,50 de LLM); pior caso com o plano de US$ 7 ~US$ 10,30 (LLM no teto de US$ 0,11 todo dia); pior caso se precisar de 2 GB ~US$ 28,30. Saída e build não devem passar do incluso (respostas de ~5 KB; build de ~5 min). Decisão do plano: depois de medir na etapa 11.
- **LLM**: externo (EmpirioLabs), chamado só pelo app.
- **Front-end**: decisão em aberto (a API funciona sozinha com `curl`).

## API (`com.cblolz.api`, etapa 8)

- `POST /api/ask`, `Content-Type: application/json`, corpo `{"question": "..."}` (no máximo 4 KB; a pergunta, 500 caracteres). Resposta 200: `{"answer", "sql", "assumptions", "data": {"columns", "rows"}, "notes"}`. `notes` traz em português o que um limite cortou. Quando o banco não responde à pergunta, `sql` e `data` vêm null. Custo e tokens ficam só no log.
- Erros sempre como `{"error": "<CÓDIGO>", "message": "<frase em português>"}`, nunca com stack trace ou detalhe interno (`ApiExceptionHandler`):

| Situação | HTTP | `error` |
| --- | --- | --- |
| JSON malformado, corpo que não é JSON | 400 / 415 | `INVALID_REQUEST` |
| Pergunta vazia ou com mais de 500 caracteres | 400 | `INVALID_QUESTION` |
| Corpo com mais de 4 KB (por Content-Length ou contado durante a leitura, se vier em pedaços) | 413 | `PAYLOAD_TOO_LARGE` |
| Limite do IP, ou o IP já tem uma pergunta rodando | 429 + Retry-After | `RATE_LIMITED` |
| Teto diário do LLM | 429 + Retry-After (até 0h UTC) | `DAILY_LIMIT` |
| Sem SQL válido depois de 3 tentativas | 422 | `NO_VALID_SQL` |
| Executor ocupado ou API em pausa | 503 + Retry-After | `BUSY` |
| LLM ou banco indisponível, sem crédito, sem chave | 503 + Retry-After | `UNAVAILABLE` |
| Passou de 60 s | 504 | `TIMEOUT` |
| Outro método, outro endereço | 405 / 404 | `METHOD_NOT_ALLOWED` / `NOT_FOUND` |
| Qualquer outra coisa | 500 | `INTERNAL` (frase genérica; detalhe no log) |

- **Rate limit** (`RateLimiter`, Bucket4j 8.17 em memória, `api.*` no application.yml): por IP, 5 perguntas por minuto e 30 por hora, e 1 por vez. Cada consulta pesada da pergunta (SQL que terminou em `MEMORY` ou `TIMEOUT`, contada pelo `Analyst` em `heavyQueries`) cobra mais 5 do IP, que fica devendo. Mais de 6 consultas pesadas por minuto, somando todos os IPs, pausam a API por 60 s (o worker é um só: RT-010). Guarda no máximo 10 mil IPs e esquece os menos recentes. Zera quando o app reinicia.
- **IP do cliente** (`api.client-ip`, variável `API_CLIENT_IP`): `remote-addr` local; no Render, `x-forwarded-for-last`, a última entrada do `X-Forwarded-For`, que o proxy da plataforma acrescenta. As primeiras entradas vêm do cliente e podem ser forjadas (testado). Confirmar no Render na etapa 11. Nos logs o IP aparece como um HMAC-SHA256 curto (8 hex), com chave aleatória de 256 bits por execução, nunca guardada (LGPD), nunca em texto. HMAC em vez de SHA-256 com sal porque é a construção feita para hash com chave; SipHash ficou de fora por não estar no JDK.
- Sem CORS por enquanto: depende da decisão do front-end.
- Testes: `RateLimiterTest` (relógio falso), `ClientIpTest`, `AskControllerTest` (MockMvc, analista simulado) e `AskApiIT` (app real numa porta aleatória, worker real sobre a fixture, `FakeLlmServer` no lugar do provedor).

## Provedor de LLM: EmpirioLabs AI (pouco conhecido; resumo da documentação, lida em 2026-12-09)

A documentação completa fica em `EMPIRO-LABS-DOCS.md`, local e fora do git. Ela foi colada pelo usuário e não pode ser commitada.

- **API**: `https://api.empiriolabs.ai`, tudo sob `/v1/`. `POST /v1/chat/completions` é **compatível com a OpenAI**. Também há `/v1/responses`, `/v1/messages` (formato Anthropic) e `/v1beta/models/<id>:generateContent` (formato Gemini).
- **Autenticação**: `Authorization: Bearer sk-empiriolabs-...`. A chave fica em `EMPIRIOLABS_API_KEY` no `.env`, que o Claude nunca lê. Para conferir a chave sem gastar: `GET /v1/account/usage?limit=1` dá 200 com o saldo, ou 401. `GET /v1/models` é público e não confere a chave.
- **Modelo escolhido**: `qwen3-7-flash` (Qwen3.7 Flash, Alibaba; alias `qwen3.7-flash`). Contexto de 983,6K tokens, até 65.536 de saída, região global. Suporta reasoning, function calling e **saída estruturada com JSON Schema** (`response_format`).
- **Preço** (faixa até 32K tokens de prompt, onde o cblolz fica): entrada US$ 0,03 por 1M tokens, saída US$ 0,13 por 1M, cache implícito US$ 0,006 por 1M. **Tokens de raciocínio são cobrados como saída.** As ferramentas embutidas (`tool_web_search` etc., US$ 0,03 por chamada) ficam desligadas. O usuário colocou US$ 5 de crédito. Cada resposta traz `usage` e o custo (`cost_usd`).
- **Parâmetros que importam**: `temperature` (padrão 0,7), `enable_thinking` (**padrão true**: raciocina antes, gasta tokens de saída; `reasoning_effort` none/low/medium/high/max, `thinking_budget`), `seed`, `max_tokens`, `response_format` (JSON mode ou JSON Schema). Ligar ou não o raciocínio é decisão a medir com os evals.
- **Limites da conta**: 50 requisições por minuto, 2M tokens por minuto. Erros: 401 (chave), **402 (sem crédito)**, 429 (limite; tentar de novo com espera exponencial).
- **Integração (etapa 7)**: Spring AI (`OpenAiChatModel`) com `base-url` = `https://api.empiriolabs.ai`. Os parâmetros que não são da OpenAI vão pelo `extraBody` do `OpenAiChatOptions`, que chega na raiz do JSON (testado em `SpringAiLlmClientTest`). O `cost_usd` do provedor não passa pela abstração: o custo é **calculado pelos tokens × preços do perfil**, e bateu com o do provedor até a última casa (conferido em `GET /v1/account/usage`, que lista cada chamada com tokens, cache e custo).
- **Cache implícito**: o prompt de sistema é idêntico entre chamadas, e a partir da segunda pergunta ~6.000 dos ~6.300 tokens vêm do cache (US$ 0,006 por 1M em vez de 0,03).

## Analista (`com.cblolz.analyst`, etapa 7)

- `Analyst.ask(pergunta)` → `Answer(answer, sql, assumptions, data, usage)`. O código controla o laço com os limites da seção acima: pede o SQL (JSON `{"sql", "assumptions", "cannot_answer"}`), roda no `SqlExecutor`, manda o `detailForModel` de volta quando falha (até 3 tentativas) e faz 1 chamada para redigir a resposta a partir de até 50 linhas / 8 KB do resultado, com as notas de corte. `cannot_answer` (o banco não responde à pergunta) encerra sem SQL e com 1 chamada. JSON inválido conta como tentativa. Falhas viram `AnalystException` com `kind` e uma frase em português (`userMessage`).
- `SqlPrompt`: o prompt de sistema vem do `SqlExecutor.schema()` (tabelas, tipos e COMMENTs lidos do banco) + as regras + a lista `SqlValidator.allowedFunctions()`. ~22 KB, ~6.300 tokens. **Nunca cita o dataset de evals** (`SqlPromptTest` confere). Duas regras gerais entraram depois do primeiro teste ao vivo: não restringir fase/torneio/período além do que a pergunta diz ("split 2" inclui os playoffs) e trazer todos os empatados (`QUALIFY rank() ... = 1`), não `LIMIT 1`.
- `SpringAiLlmClient`: o cliente Spring AI é montado na primeira chamada (o app sobe sem chave). Em toda chamada vai `enable_thinking` explícito (o Gemma desliga o raciocínio sozinho com `response_format` se o campo faltar). O SQL pede `json_schema` estrito ou `json_object`, conforme o perfil; a resposta é texto e nunca raciocina. `RetryTemplate` próprio: 429 e 5xx tentam de novo 2 vezes (1 s, 2 s); 401/403 viram `LLM_MISCONFIGURED`, 402 `LLM_OUT_OF_CREDIT`, sem repetir. O tempo limite de leitura é o `call-timeout`, e o `Analyst` abandona a chamada que passar do prazo da pergunta.
- **Perfis** (`llm.models`): o modelo vem de `LLM_MODEL` ou `--llm.model`, e um modelo sem perfil impede o app de subir. O raciocínio liga com `--llm.thinking=on` e é limitado por `thinking_budget` (Qwen3.7, Qwen4, Gemma), `reasoning_effort` low (Qwen3.6) ou nada (GLM-4.7). **GLM-5.3-Flash e Muse Ember ficaram de fora**: o raciocínio deles não desliga.
- **Primeiro teste ao vivo** (2026-12-09, as 5 perguntas do dataset, `qwen3-7-flash`): com raciocínio desligado, 4 de 5 certas, ~5 s e ~US$ 0,00007 por pergunta (com cache); com raciocínio ligado (budget 1024, sempre gasto inteiro), 5 de 5, ~15 s e ~US$ 0,0002, com 1 correção automática (coluna inexistente → corrigida na 2ª tentativa). O erro sem raciocínio foi a armadilha das execuções: somou `team_game_stats.kills` (860) em vez da soma dos jogadores (859). Recusas funcionaram ("vendas de itens", "CBLOL 2024"). Gemma, Qwen4 e Qwen3.6 acertaram uma pergunta cada, em 3 a 4 s. O GLM-4.7-Flash (grátis) acertou, mas levou 28 s, deu 429 ("temporarily rate limited") na primeira tentativa e estourou os 20 s com raciocínio. A comparação de verdade é a etapa 9.
- **Para a etapa 9**: o COMMENT de `games.split` deveria dizer que "split N" inclui os playoffs (hoje está só no prompt). Mudar COMMENT exige gerar o banco de novo e publicar `data-lta-south-2025-v2`, porque o schema do prompt é lido do banco. Com 5 perguntas o dataset é pequeno demais para escolher modelo, e as próximas devem ser novas (as regras do prompt já foram ajustadas olhando para estas 5).

## Red team do executor (`.claude/agents/sql-red-team.md`)

- Agente que simula um atacante com controle total do SQL que chega ao `SafeQueryExecutor` (o pior caso de uma injeção de prompt no LLM). Ele roda ataques só por `scripts/red-team-run.sh`, com memória e tempo limitados, e registra os achados em `security/red-team.md`, com reprodução, gravidade, correção proposta e o teste que provaria a correção. Não altera o código do projeto.
- `security/` fica **fora do git**: o repositório é público e não deve publicar brechas abertas. Quando uma brecha é corrigida, o ataque vira teste de regressão versionado (`SqlValidatorTest`, `QueryEngineTest`, `SafeQueryExecutorIT`).
- Sessão 2 (2026-12-09, ~90 ataques, contra o worker isolado): RT-001 a RT-008 confirmados corrigidos; RT-009 (SHOW/DESCRIBE/SUMMARIZE) corrigido → `SqlValidatorTest.refusesShowDescribeAndSummarize`; RT-010 (worker único) fica para o rate limit da etapa 8.
- Sessão 1 (2026-12-09, 105 ataques): RT-001 a RT-008, corrigidos na etapa 6.5. Regressões: RT-001 → `SafeQueryExecutorIT.aQueryThatEscapesDuckDbsMemoryLimitStopsAtTheWorkersCap`; RT-002/007/008 → `SqlValidatorTest.refusesTooDeepExpressions`; RT-003 → `SqlValidatorTest.refusesNotMaterializedCtes` e `SafeQueryExecutorIT.aQueryPastTheHardDeadlineGetsTheWorkerKilled`; RT-004 → o mesmo IT; RT-005/006 → `QueryEngineTest.modelDetailsDropSetAdviceLinksAndMemoryFigures` e `modelDetailsKeepUrlsAndRelativePathsTheQueryWrote`.
- Rodar contra o executor atual e de novo depois de cada mudança na segurança, como a etapa 6.5. A cada sessão, o agente reteste primeiro os achados abertos.

## Fluxo de trabalho

- Uma etapa por vez; cada uma termina com `./mvnw verify` passando e um commit.
- Na dúvida, perguntar em vez de assumir. Consultar antes de instalar algo ou mudar o plano.
- Registrar aqui novas convenções e decisões conforme o projeto avança.

## Roadmap

0. ✅ Esqueleto + quality gates + CI
1. ✅ Cliente do Leaguepedia (ritmo, espera progressiva, cache, paginação, busca em lote, login por Bot Password)
2. ✅ Ingestão crua (tabelas Cargo, JSON da partida, timeline, Data Dragon) em `raw/`
3. ✅ Transformação parte 1: dimensões, partidas e estatísticas de time e de jogador, mais o gate de COMMENT
3.5. ✅ Schema renomeado para inglês (nomes e valores de categoria; COMMENTs continuam em português)
4. ✅ Transformação parte 2: eventos, frames, compras e picks/bans
5. ✅ Publicação do `.duckdb` e do cru no GitHub Releases + README com crédito
6. ✅ Validação e execução seguras do SQL
6.5. ✅ Consultas num processo separado (worker) com RLIMIT_DATA, ambiente vazio e prazo duro que mata o worker; limite de profundidade e CTE `NOT MATERIALIZED` barrados; mensagens sem sugestões do DuckDB; `SqlExecutor` + `schema()` prontos para a etapa 7.
7. ✅ Pergunta → SQL → resposta (`Analyst`, Spring AI, provedor e modelo por variável de ambiente; EmpirioLabs `qwen3-7-flash` como padrão, 5 perfis) + comando `ask`
8. ✅ `POST /api/ask` com erros padronizados, limite de corpo e **rate limit por IP** (Bucket4j), incluindo o peso das consultas pesadas e a pausa global (RT-010)
9. Evals (`evals/dataset.yaml`, runner, relatório)
10. CI com evals e acurácia mínima
11. Dockerfile multi-stage + teste com `docker run -m 512m`
