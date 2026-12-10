# cblolz

[![Netlify Status](https://api.netlify.com/api/v1/badges/429a040a-2fee-4174-b945-d2a1530e2fae/deploy-status)](https://app.netlify.com/projects/cblolz/deploys)

Analista de bolso do CBLOL: você pergunta em português, um LLM escreve o SQL, o SQL roda num banco
DuckDB somente leitura e a resposta vem com o SQL usado, as suposições feitas e os dados.

```text
POST /api/ask  {"question": "Quem teve mais first bloods no split 2 de 2025?"}
→ {"answer": "Disamis, com 7 first bloods em 27 jogos.", "sql": "SELECT ...", "assumptions": [...], "data": [...]}
```

O repositório tem duas partes:

- [`api/`](api/): o backend (Java 25, Spring Boot, DuckDB), com a ingestão, a transformação, os
  evals e a imagem Docker que roda no Render (`https://cblolz.onrender.com`);
- [`web/`](web/): o site (Vite + TypeScript, sem framework), publicado no Netlify, que chama a API.

## Os dados

**LTA South 2025** (Split 1, Split 2, Split 2 Playoffs e Split 3): 194 jogos. Em 2025 a liga
brasileira fez parte da LTA; o CBLOL volta em 2026.

O banco `cblolz.duckdb` tem 11 tabelas, todas com descrição em cada coluna (é o que o LLM lê):

| Tabela | Conteúdo |
| --- | --- |
| `teams`, `players`, `champions`, `items` | cadastros |
| `games` | um jogo por linha: torneio, data, patch, duração, lados, vencedor |
| `team_game_stats`, `player_game_stats` | estatísticas de fim de jogo por time e por jogador |
| `picks_bans` | o draft completo, na ordem oficial |
| `game_events` | abates, objetivos e estruturas, com o momento e os envolvidos |
| `player_frames` | ouro, XP e CS de cada jogador minuto a minuto |
| `item_purchases` | compras de itens, com o momento |

**Como os dados são conferidos:** cada jogo cruza duas fontes (o placar do Leaguepedia e o JSON da
partida da Riot) e a timeline contra os totais do jogo; qualquer divergência para a geração do
banco. Os números foram comparados com o [gol.gg](https://gol.gg) nos quatro torneios.

### Baixar

Os dados ficam nos [Releases](../../releases) do repositório, não no git:

- `cblolz.duckdb.zst`: o banco pronto;
- `raw-lta-south-2025.tar.zst`: o cru (tabelas do Leaguepedia, JSON e timeline de cada partida,
  Data Dragon), de onde o banco é gerado;
- `SHA256SUMS`.

```bash
cd api
scripts/fetch-data.sh data-lta-south-2025-v1   # baixa, confere o SHA-256 e extrai em raw/ e data/
```

## Rodar

Requisitos: Java 25 (a versão exata está em `api/.tool-versions`, para o asdf). Para os scripts de dados: `bash`, `curl` e `zstd`. Os comandos do backend
rodam de dentro de `api/`.

```bash
cd api
./mvnw verify                                                # testes e quality gates
scripts/fetch-data.sh data-lta-south-2025-v1                 # dados do Release
./mvnw spring-boot:run -Dspring-boot.run.profiles=transform  # gera data/cblolz.duckdb a partir de raw/
```

Para baixar tudo de novo do Leaguepedia em vez de usar o Release, crie uma
[Bot Password](https://lol.fandom.com/wiki/Special:BotPasswords) e coloque no `.env`
(`LEAGUEPEDIA_BOT_USER=Usuario@Bot` e `LEAGUEPEDIA_BOT_PASSWORD=...`), depois rode
`./mvnw spring-boot:run -Dspring-boot.run.profiles=ingest` (5 a 10 minutos, respeitando o limite
de requisições da API).

### O site

Requisitos: Node 26 e pnpm (versões em `web/.tool-versions` e no `package.json`).

```bash
cd web
pnpm install
pnpm dev         # localhost:5173, repassando /api para o backend em localhost:8080
pnpm run verify  # Prettier, tsc, testes e o build de produção (o que o CI e o Netlify rodam)
```

O visual segue o [`web/DESIGN.md`](web/DESIGN.md) (análise do getdesign.md), com Inter Tight, Inter e
JetBrains Mono (licença OFL) servidas pelo próprio site.

## Stack

Java 25, Spring Boot 3, Spring AI (provedor de LLM escolhido por variável de ambiente), DuckDB
embutido. O SQL gerado vai rodar numa conexão somente leitura, com tempo e linhas limitados, e só
um único `SELECT` será aceito (etapa 6).

## Licença e créditos

- **Código:** [MIT](LICENSE).
- **Dados:** derivados do [Leaguepedia](https://lol.fandom.com), licenciado sob
  [CC BY-SA 3.0](https://creativecommons.org/licenses/by-sa/3.0/). O banco e o cru publicados nos
  Releases seguem a mesma licença (CC BY-SA 3.0), com crédito ao Leaguepedia e seus editores.
  Nomes de campeões e itens vêm do Data Dragon da Riot Games.

cblolz isn't endorsed by Riot Games and doesn't reflect the views or opinions of Riot Games or anyone
officially involved in producing or managing Riot Games properties. Riot Games, and all associated
properties are trademarks or registered trademarks of Riot Games, Inc.
