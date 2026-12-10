# Segurança do cblolz

O cblolz recebe uma pergunta em português, pede a um LLM uma consulta SQL, roda essa consulta num
banco DuckDB somente leitura e devolve a resposta. A premissa de tudo o que está aqui: **o LLM não é
uma defesa**. Tudo o que ele devolve (o SQL, as suposições, a recusa, o texto da resposta) pode ser o
que um atacante quiser, então só vale o que o código, o DuckDB e o sistema operacional impõem.

## Como relatar uma vulnerabilidade

Pela aba Security do repositório no GitHub, em "Report a vulnerability" (aviso privado). Não
abra issue pública. Testes só no ambiente local (o `scripts/render-like.sh` reproduz o container de produção),
nunca no site no ar.

## O LLM não é um canal de texto livre

| Controle | Valor |
| --- | --- |
| O modelo responde num JSON com formato fixo (`sql`, `assumptions`, `cannot_answer`); fora dele, a tentativa não vale | JSON Schema estrito, ou modo JSON |
| O SQL passa pelo validador (um único `SELECT`, só funções permitidas, tamanho, profundidade) antes de rodar | 10.000 caracteres, 64 níveis |
| Texto escrito dentro do SQL (`SELECT 'frase' AS "título"`), que apareceria nas células e nos cabeçalhos | textos entre aspas até 50 caracteres (200 somando todos), nomes de coluna até 40 |
| Suposições mostradas ao usuário | até 3, cada uma com até 200 caracteres; as que citam SQL, banco ou colunas são descartadas |
| Recusa (`cannot_answer`) | até 300 caracteres; acima disso, uma frase fixa |
| Resposta escrita | JSON com formato fixo: um texto de até 280 caracteres, ou uma frase de até 150 e uma lista de até 50 itens (nome até 80, valor até 40); fora do formato, uma frase fixa |
| `max_tokens` | 1.024 na chamada do SQL, 2.048 na da resposta |
| O SQL gerado | não sai da API (fica no log do servidor) |
| Corpo enviado ao provedor | lista fixa de parâmetros (modelo da configuração, mensagens, `max_tokens`, `temperature`, `seed`, `response_format`, `enable_thinking`); nunca ferramentas nem busca na web, que são cobradas à parte. Um teste confere o corpo de cada modelo |
| Chamadas por pergunta | até 3 tentativas de SQL e 4 chamadas ao LLM, 20 s por chamada, 60 s por pergunta, 15 s guardados para a resposta |
| Gasto | teto diário global de US$ 0,11 |

Na tela, tudo o que vem da API entra como texto (`textContent`), nunca como HTML, e o site é servido
com uma CSP que só permite arquivos do próprio site e a API.

## Limites da API

| Limite | Valor padrão |
| --- | --- |
| Perguntas por IP | 5 por minuto, 30 por hora, 1 por vez |
| Espera depois de uma consulta que estourou memória ou tempo | 1 min, dobrando a cada nova, até 1 h |
| Perguntas ao mesmo tempo, somando todos | 2; a próxima espera até 10 s e recebe `503 BUSY` com `Retry-After` |
| Consultas SQL ao mesmo tempo | 2 |
| Corpo da requisição | 4 KB |
| Pergunta | até 500 caracteres, sem caracteres de controle (quebra de linha e tab podem) |
| Cabeçalhos | 8 KB |
| Conexões | 100 abertas, 20 na fila, 10 s para enviar a requisição |
| CORS | só a origem do site (`API_CORS_ORIGINS`), `GET` e `POST`, sem credenciais |

O IP do cliente é o último valor do `X-Forwarded-For`, o que o proxy do Render acrescenta. Os
anteriores vêm do cliente e são ignorados.

## O processo que roda o SQL

O DuckDB nunca roda no processo da API. Ele roda num processo separado, o worker, que:

- sobe com o ambiente vazio (nenhuma chave chega a ele) e com limite de memória do sistema
  operacional (256 MB);
- roda sob um filtro seccomp próprio: sem rede, sem criar processos, sem mandar sinais a outros
  processos;
- abre o banco somente leitura, sem acesso a arquivos externos nem extensões, e confere essas
  configurações logo depois de abrir (e falha se alguma não pegou);
- é morto e trocado quando uma consulta passa do prazo (5 s + 2 s).

A chave do LLM só existe na memória do processo da API, que fica protegido contra leitura por outros
processos do mesmo usuário.

## O que fica guardado

O cblolz não tem banco gravável, conta de usuário, cookie nem sessão. Ele só escreve no log do
servidor:

- o começo de cada pergunta (até 200 caracteres), o resultado (respondida, recusada, erro), o tempo,
  o custo estimado e os tokens;
- um código de 8 caracteres no lugar do IP (HMAC-SHA256 com uma chave aleatória que muda a cada
  reinício e nunca é gravada): dá para seguir um cliente durante uma execução, não para descobrir o
  IP;
- a cada 15 minutos, uma linha `API_STATS` com as contagens (respondidas, recusadas pelo limite,
  ocupado, consultas pesadas, cada tipo de erro) e o gasto estimado do dia, sem IP nem pergunta.

O log fica no Render, pelo tempo do plano contratado. A pergunta também vai ao provedor do LLM
(EmpirioLabs AI) para gerar o SQL e a resposta. Não escreva dados pessoais nas perguntas.

## Imagem e dependências

- Imagens base fixadas por digest; o app e o worker rodam como usuário sem privilégio, sem
  capabilities, com `no-new-privileges`.
- No CI: gitleaks em todo o histórico, Trivy na imagem e no lockfile do front-end (falha com
  vulnerabilidade `HIGH` ou `CRITICAL` que tenha correção) e Dependabot semanal para Maven, Docker,
  pnpm e GitHub Actions.
- Chave do LLM só por variável de ambiente (no Render) ou pelo `.env` local, fora do git.

## Riscos conhecidos

- Quem tem muitos IPs pode manter o worker reiniciando (cada troca leva ~6 s com 0,1 CPU). Os
  outros usuários esperam ou recebem `BUSY`, mas a API não para.
- Com código nativo rodando no worker (só por uma falha no DuckDB), ele ainda poderia escrever em
  `/tmp` e ler o que o usuário do app lê (o código e o banco, que são públicos; a chave não).
