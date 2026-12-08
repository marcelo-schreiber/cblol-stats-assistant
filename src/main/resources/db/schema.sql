-- Schema do cblol.duckdb. Os COMMENTs vão para o prompt do LLM: descrevem o significado, a
-- unidade e os valores possíveis de cada coluna. Um teste falha se alguma coluna ficar sem COMMENT.
-- Regra do arquivo: cada comando termina com ";" no fim da linha, e nenhum texto de COMMENT usa ";".

CREATE TABLE times (
  id INTEGER PRIMARY KEY,
  nome VARCHAR NOT NULL,
  sigla VARCHAR,
  pais VARCHAR,
  organizacao VARCHAR NOT NULL,
  pagina_leaguepedia VARCHAR NOT NULL UNIQUE
);
COMMENT ON TABLE times IS 'Times que jogaram a liga, um por página do Leaguepedia. Um mesmo clube pode ter mais de um time ao longo do ano: Isurus Estral (splits 1 e 2) e Isurus (split 3) são a organização ''Isurus''. Para perguntas sobre um clube no ano todo, agrupe por organizacao.';
COMMENT ON COLUMN times.id IS 'Identificador interno do time.';
COMMENT ON COLUMN times.nome IS 'Nome do time, ex.: ''LOUD'', ''paiN Gaming'', ''FURIA'', ''Vivo Keyd Stars''. Compare com ILIKE para tolerar variações de grafia.';
COMMENT ON COLUMN times.sigla IS 'Sigla oficial, ex.: ''LOUD'', ''PAIN'', ''FUR'', ''VKS'', ''RED'', ''FX'', ''LEV''.';
COMMENT ON COLUMN times.pais IS 'País da organização, em inglês: ''Brazil'' ou ''Argentina''.';
COMMENT ON COLUMN times.organizacao IS 'Clube a que o time pertence. Igual a nome, exceto quando o clube jogou com mais de um nome: ''Isurus'' reúne ''Isurus Estral'' e ''Isurus''. Use organizacao para totais de um clube no ano, ex.: WHERE t.organizacao ILIKE ''isurus''.';
COMMENT ON COLUMN times.pagina_leaguepedia IS 'Título da página do time no Leaguepedia (lol.fandom.com).';

CREATE TABLE jogadores (
  id INTEGER PRIMARY KEY,
  nick VARCHAR NOT NULL,
  nome_real VARCHAR,
  pais VARCHAR,
  data_nascimento DATE,
  funcao_principal VARCHAR,
  pagina_leaguepedia VARCHAR NOT NULL UNIQUE
);
COMMENT ON TABLE jogadores IS 'Jogadores profissionais que atuaram em pelo menos uma partida.';
COMMENT ON COLUMN jogadores.id IS 'Identificador interno do jogador.';
COMMENT ON COLUMN jogadores.nick IS 'Nick do jogador, ex.: ''tinowns'', ''Robo'', ''Route''. Compare com ILIKE, pois a grafia de maiúsculas varia.';
COMMENT ON COLUMN jogadores.nome_real IS 'Nome completo do jogador.';
COMMENT ON COLUMN jogadores.pais IS 'País de nascimento, em inglês, ex.: ''Brazil'', ''Argentina'', ''South Korea''.';
COMMENT ON COLUMN jogadores.data_nascimento IS 'Data de nascimento.';
COMMENT ON COLUMN jogadores.funcao_principal IS 'Função mais jogada nestes dados: ''top'', ''jungle'', ''mid'', ''adc'' ou ''suporte''.';
COMMENT ON COLUMN jogadores.pagina_leaguepedia IS 'Título da página do jogador no Leaguepedia, estável mesmo se ele trocar de nick.';

CREATE TABLE campeoes (
  id INTEGER PRIMARY KEY,
  chave VARCHAR NOT NULL,
  nome VARCHAR NOT NULL,
  titulo VARCHAR,
  classes VARCHAR[]
);
COMMENT ON TABLE campeoes IS 'Campeões de League of Legends, segundo o Data Dragon da Riot.';
COMMENT ON COLUMN campeoes.id IS 'Identificador numérico do campeão na Riot.';
COMMENT ON COLUMN campeoes.chave IS 'Chave técnica sem espaços nem apóstrofos, ex.: ''KSante'', ''MonkeyKing''.';
COMMENT ON COLUMN campeoes.nome IS 'Nome do campeão como aparece no jogo, ex.: ''K''''Sante'', ''Wukong'', ''Kai''''Sa''. É o mesmo valor de estatisticas_jogador_partida.campeao.';
COMMENT ON COLUMN campeoes.titulo IS 'Título do campeão em português, ex.: ''o Orgulho de Nazumah''.';
COMMENT ON COLUMN campeoes.classes IS 'Classes do campeão, em inglês: ''Fighter'' (lutador), ''Tank'' (tanque), ''Mage'' (mago), ''Assassin'' (assassino), ''Marksman'' (atirador), ''Support'' (suporte). Use list_contains(classes, ''Tank'').';

CREATE TABLE itens (
  id INTEGER PRIMARY KEY,
  nome VARCHAR NOT NULL,
  nome_en VARCHAR,
  preco_total INTEGER
);
COMMENT ON TABLE itens IS 'Itens de League of Legends, segundo o Data Dragon da Riot (versão mais recente de cada item entre os patches jogados).';
COMMENT ON COLUMN itens.id IS 'Identificador numérico do item na Riot. É o valor guardado em estatisticas_jogador_partida.itens e .trinket.';
COMMENT ON COLUMN itens.nome IS 'Nome do item em português, ex.: ''Gume do Infinito''.';
COMMENT ON COLUMN itens.nome_en IS 'Nome do item em inglês, ex.: ''Infinity Edge''. Muitos jogadores usam o nome em inglês.';
COMMENT ON COLUMN itens.preco_total IS 'Preço total do item em ouro.';

CREATE TABLE partidas (
  id VARCHAR PRIMARY KEY,
  serie_id VARCHAR NOT NULL,
  jogo_na_serie INTEGER NOT NULL,
  melhor_de INTEGER,
  liga VARCHAR NOT NULL,
  torneio VARCHAR NOT NULL,
  ano INTEGER NOT NULL,
  split INTEGER NOT NULL,
  playoffs BOOLEAN NOT NULL,
  rodada VARCHAR,
  data_hora_utc TIMESTAMP NOT NULL,
  patch VARCHAR,
  versao_jogo VARCHAR,
  duracao_segundos INTEGER NOT NULL,
  time_azul_id INTEGER NOT NULL REFERENCES times (id),
  time_vermelho_id INTEGER NOT NULL REFERENCES times (id),
  vencedor_id INTEGER NOT NULL REFERENCES times (id)
);
COMMENT ON TABLE partidas IS 'Uma linha por jogo (mapa). Uma série melhor de 3 ou 5 tem várias partidas com o mesmo serie_id.';
COMMENT ON COLUMN partidas.id IS 'Identificador do jogo na Riot, ex.: ''LOLTMNT01_191597''.';
COMMENT ON COLUMN partidas.serie_id IS 'Identificador da série (confronto) a que o jogo pertence.';
COMMENT ON COLUMN partidas.jogo_na_serie IS 'Número do jogo dentro da série: 1, 2, 3...';
COMMENT ON COLUMN partidas.melhor_de IS 'Formato da série: 1, 3 ou 5 (melhor de N).';
COMMENT ON COLUMN partidas.liga IS 'Liga. Em 2025 o CBLOL não existiu: a liga brasileira foi a ''LTA Sul'' (LTA South). Perguntas sobre ''CBLOL 2025'' se referem a liga = ''LTA Sul''.';
COMMENT ON COLUMN partidas.torneio IS 'Nome do torneio, ex.: ''LTA South 2025 Split 2'', ''LTA South 2025 Split 2 Playoffs''.';
COMMENT ON COLUMN partidas.ano IS 'Ano da temporada, ex.: 2025.';
COMMENT ON COLUMN partidas.split IS 'Número do split: 1, 2 ou 3. Os playoffs do split 2 têm split = 2 e playoffs = true.';
COMMENT ON COLUMN partidas.playoffs IS 'true para jogos de playoffs (mata-mata), false para a fase regular.';
COMMENT ON COLUMN partidas.rodada IS 'Rodada ou fase segundo o Leaguepedia, ex.: ''Week 3'', ''Round 1''.';
COMMENT ON COLUMN partidas.data_hora_utc IS 'Início do jogo em UTC. Horário de Brasília = UTC - 3 horas.';
COMMENT ON COLUMN partidas.patch IS 'Patch no padrão do Leaguepedia, ex.: ''25.S1.2'', ''25.10''.';
COMMENT ON COLUMN partidas.versao_jogo IS 'Versão do cliente do jogo segundo a Riot, ex.: ''15.2.652.6393''.';
COMMENT ON COLUMN partidas.duracao_segundos IS 'Duração do jogo em segundos. Divida por 60.0 para minutos.';
COMMENT ON COLUMN partidas.time_azul_id IS 'Time do lado azul (referencia times.id).';
COMMENT ON COLUMN partidas.time_vermelho_id IS 'Time do lado vermelho (referencia times.id).';
COMMENT ON COLUMN partidas.vencedor_id IS 'Time vencedor do jogo (referencia times.id).';

CREATE TABLE estatisticas_time_partida (
  partida_id VARCHAR NOT NULL REFERENCES partidas (id),
  time_id INTEGER NOT NULL REFERENCES times (id),
  adversario_id INTEGER NOT NULL REFERENCES times (id),
  lado VARCHAR NOT NULL,
  venceu BOOLEAN NOT NULL,
  abates INTEGER NOT NULL,
  mortes INTEGER NOT NULL,
  assistencias INTEGER NOT NULL,
  ouro INTEGER NOT NULL,
  torres INTEGER NOT NULL,
  inibidores INTEGER NOT NULL,
  dragoes INTEGER NOT NULL,
  dragoes_anciao INTEGER NOT NULL,
  alma_tipo VARCHAR,
  baroes INTEGER NOT NULL,
  arautos INTEGER NOT NULL,
  vastilarvas INTEGER NOT NULL,
  atakhans INTEGER NOT NULL,
  primeiro_sangue BOOLEAN NOT NULL,
  primeira_torre BOOLEAN NOT NULL,
  primeiro_dragao BOOLEAN NOT NULL,
  primeiro_barao BOOLEAN NOT NULL,
  primeiro_inibidor BOOLEAN NOT NULL,
  PRIMARY KEY (partida_id, time_id)
);
COMMENT ON TABLE estatisticas_time_partida IS 'Uma linha por time por jogo (2 por partida). Use esta tabela para perguntas sobre times: vitórias, objetivos, first blood do time etc.';
COMMENT ON COLUMN estatisticas_time_partida.partida_id IS 'Jogo (referencia partidas.id).';
COMMENT ON COLUMN estatisticas_time_partida.time_id IS 'Time desta linha (referencia times.id).';
COMMENT ON COLUMN estatisticas_time_partida.adversario_id IS 'Time adversário no jogo (referencia times.id).';
COMMENT ON COLUMN estatisticas_time_partida.lado IS 'Lado do mapa: ''azul'' ou ''vermelho''.';
COMMENT ON COLUMN estatisticas_time_partida.venceu IS 'true se este time venceu o jogo.';
COMMENT ON COLUMN estatisticas_time_partida.abates IS 'Abates de campeões do time (igual às mortes do adversário). Pode ser 1 a mais que a soma dos abates dos jogadores quando um inimigo morre executado (por torre ou tropa). Para responder quantos abates um time fez, some estatisticas_jogador_partida.abates dos jogadores do time: é o número que sites como gol.gg mostram.';
COMMENT ON COLUMN estatisticas_time_partida.mortes IS 'Mortes de campeões do time, incluindo as execuções (morte para torre ou tropa).';
COMMENT ON COLUMN estatisticas_time_partida.assistencias IS 'Soma das assistências dos jogadores do time.';
COMMENT ON COLUMN estatisticas_time_partida.ouro IS 'Ouro total ganho pelo time.';
COMMENT ON COLUMN estatisticas_time_partida.torres IS 'Torres destruídas pelo time.';
COMMENT ON COLUMN estatisticas_time_partida.inibidores IS 'Inibidores destruídos pelo time.';
COMMENT ON COLUMN estatisticas_time_partida.dragoes IS 'Dragões elementais abatidos (sem contar o Dragão Ancião).';
COMMENT ON COLUMN estatisticas_time_partida.dragoes_anciao IS 'Dragões Anciões abatidos.';
COMMENT ON COLUMN estatisticas_time_partida.alma_tipo IS 'Alma de dragão conquistada pelo time (4 dragões elementais), em inglês: ''Infernal'', ''Mountain'', ''Ocean'', ''Cloud'', ''Hextech'', ''Chemtech''. NULL se o time não pegou alma.';
COMMENT ON COLUMN estatisticas_time_partida.baroes IS 'Barões (Baron Nashor) abatidos.';
COMMENT ON COLUMN estatisticas_time_partida.arautos IS 'Arautos do Vale (Rift Herald) abatidos.';
COMMENT ON COLUMN estatisticas_time_partida.vastilarvas IS 'Vastilarvas (Void Grubs) abatidas.';
COMMENT ON COLUMN estatisticas_time_partida.atakhans IS 'Atakhans abatidos.';
COMMENT ON COLUMN estatisticas_time_partida.primeiro_sangue IS 'true se o time fez o primeiro abate (first blood) do jogo.';
COMMENT ON COLUMN estatisticas_time_partida.primeira_torre IS 'true se o time destruiu a primeira torre do jogo.';
COMMENT ON COLUMN estatisticas_time_partida.primeiro_dragao IS 'true se o time abateu o primeiro dragão do jogo.';
COMMENT ON COLUMN estatisticas_time_partida.primeiro_barao IS 'true se o time abateu o primeiro Barão do jogo.';
COMMENT ON COLUMN estatisticas_time_partida.primeiro_inibidor IS 'true se o time destruiu o primeiro inibidor do jogo.';

CREATE TABLE estatisticas_jogador_partida (
  partida_id VARCHAR NOT NULL REFERENCES partidas (id),
  jogador_id INTEGER NOT NULL REFERENCES jogadores (id),
  time_id INTEGER NOT NULL REFERENCES times (id),
  adversario_id INTEGER NOT NULL REFERENCES times (id),
  funcao VARCHAR NOT NULL,
  lado VARCHAR NOT NULL,
  venceu BOOLEAN NOT NULL,
  campeao_id INTEGER NOT NULL REFERENCES campeoes (id),
  campeao VARCHAR NOT NULL,
  abates INTEGER NOT NULL,
  mortes INTEGER NOT NULL,
  assistencias INTEGER NOT NULL,
  ouro INTEGER NOT NULL,
  ouro_gasto INTEGER NOT NULL,
  cs INTEGER NOT NULL,
  cs_selva INTEGER NOT NULL,
  nivel INTEGER NOT NULL,
  dano_campeoes INTEGER NOT NULL,
  dano_fisico_campeoes INTEGER NOT NULL,
  dano_magico_campeoes INTEGER NOT NULL,
  dano_verdadeiro_campeoes INTEGER NOT NULL,
  dano_total INTEGER NOT NULL,
  dano_recebido INTEGER NOT NULL,
  dano_mitigado INTEGER NOT NULL,
  dano_torres INTEGER NOT NULL,
  dano_objetivos INTEGER NOT NULL,
  cura INTEGER NOT NULL,
  cura_aliados INTEGER NOT NULL,
  escudo_aliados INTEGER NOT NULL,
  tempo_cc_segundos INTEGER NOT NULL,
  placar_visao INTEGER NOT NULL,
  wards_colocadas INTEGER NOT NULL,
  wards_destruidas INTEGER NOT NULL,
  control_wards_compradas INTEGER NOT NULL,
  abates_duplos INTEGER NOT NULL,
  abates_triplos INTEGER NOT NULL,
  abates_quadruplos INTEGER NOT NULL,
  pentakills INTEGER NOT NULL,
  maior_sequencia_abates INTEGER NOT NULL,
  abates_solo INTEGER,
  primeiro_sangue_abate BOOLEAN NOT NULL,
  primeiro_sangue_assistencia BOOLEAN NOT NULL,
  primeira_torre_abate BOOLEAN NOT NULL,
  primeira_torre_assistencia BOOLEAN NOT NULL,
  torres_destruidas INTEGER NOT NULL,
  placas_torre INTEGER,
  objetivos_roubados INTEGER NOT NULL,
  participacao_abates DOUBLE,
  vantagem_maxima_cs INTEGER,
  tempo_morto_segundos INTEGER NOT NULL,
  itens INTEGER[] NOT NULL,
  trinket INTEGER,
  runa_principal VARCHAR,
  arvore_primaria VARCHAR,
  arvore_secundaria VARCHAR,
  feiticos VARCHAR[],
  PRIMARY KEY (partida_id, jogador_id)
);
COMMENT ON TABLE estatisticas_jogador_partida IS 'Uma linha por jogador por jogo (10 por partida). Use esta tabela para perguntas sobre jogadores e campeões: KDA, first bloods, dano, visão, pentakills etc.';
COMMENT ON COLUMN estatisticas_jogador_partida.partida_id IS 'Jogo (referencia partidas.id).';
COMMENT ON COLUMN estatisticas_jogador_partida.jogador_id IS 'Jogador (referencia jogadores.id).';
COMMENT ON COLUMN estatisticas_jogador_partida.time_id IS 'Time do jogador neste jogo (referencia times.id).';
COMMENT ON COLUMN estatisticas_jogador_partida.adversario_id IS 'Time adversário neste jogo (referencia times.id).';
COMMENT ON COLUMN estatisticas_jogador_partida.funcao IS 'Função no jogo: ''top'' (topo), ''jungle'' (caçador/selva), ''mid'' (meio), ''adc'' (atirador/bot) ou ''suporte''.';
COMMENT ON COLUMN estatisticas_jogador_partida.lado IS 'Lado do mapa: ''azul'' ou ''vermelho''.';
COMMENT ON COLUMN estatisticas_jogador_partida.venceu IS 'true se o time do jogador venceu o jogo.';
COMMENT ON COLUMN estatisticas_jogador_partida.campeao_id IS 'Campeão jogado (referencia campeoes.id).';
COMMENT ON COLUMN estatisticas_jogador_partida.campeao IS 'Nome do campeão jogado, ex.: ''Azir'', ''K''''Sante''. Igual a campeoes.nome.';
COMMENT ON COLUMN estatisticas_jogador_partida.abates IS 'Abates (kills).';
COMMENT ON COLUMN estatisticas_jogador_partida.mortes IS 'Mortes (deaths).';
COMMENT ON COLUMN estatisticas_jogador_partida.assistencias IS 'Assistências (assists). KDA = (abates + assistencias) / mortes, tratando mortes = 0 como 1.';
COMMENT ON COLUMN estatisticas_jogador_partida.ouro IS 'Ouro ganho no jogo.';
COMMENT ON COLUMN estatisticas_jogador_partida.ouro_gasto IS 'Ouro gasto no jogo.';
COMMENT ON COLUMN estatisticas_jogador_partida.cs IS 'Creep score: tropas + monstros neutros abatidos.';
COMMENT ON COLUMN estatisticas_jogador_partida.cs_selva IS 'Monstros neutros (selva) abatidos, já incluídos em cs.';
COMMENT ON COLUMN estatisticas_jogador_partida.nivel IS 'Nível do campeão no fim do jogo (1 a 18).';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_campeoes IS 'Dano total causado a campeões inimigos.';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_fisico_campeoes IS 'Parte física do dano a campeões.';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_magico_campeoes IS 'Parte mágica do dano a campeões.';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_verdadeiro_campeoes IS 'Parte de dano verdadeiro do dano a campeões.';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_total IS 'Dano total causado a tudo (campeões, tropas, monstros, estruturas).';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_recebido IS 'Dano total recebido.';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_mitigado IS 'Dano recebido que foi mitigado (absorvido por resistências, escudos etc.).';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_torres IS 'Dano causado a torres.';
COMMENT ON COLUMN estatisticas_jogador_partida.dano_objetivos IS 'Dano causado a objetivos (dragões, Barão, Arauto, torres).';
COMMENT ON COLUMN estatisticas_jogador_partida.cura IS 'Cura total realizada.';
COMMENT ON COLUMN estatisticas_jogador_partida.cura_aliados IS 'Cura realizada em aliados.';
COMMENT ON COLUMN estatisticas_jogador_partida.escudo_aliados IS 'Escudo concedido a aliados.';
COMMENT ON COLUMN estatisticas_jogador_partida.tempo_cc_segundos IS 'Tempo, em segundos, de controle de grupo (CC) aplicado em inimigos.';
COMMENT ON COLUMN estatisticas_jogador_partida.placar_visao IS 'Placar de visão (vision score).';
COMMENT ON COLUMN estatisticas_jogador_partida.wards_colocadas IS 'Sentinelas (wards) colocadas.';
COMMENT ON COLUMN estatisticas_jogador_partida.wards_destruidas IS 'Sentinelas inimigas destruídas.';
COMMENT ON COLUMN estatisticas_jogador_partida.control_wards_compradas IS 'Sentinelas de controle (control wards) compradas.';
COMMENT ON COLUMN estatisticas_jogador_partida.abates_duplos IS 'Abates duplos (double kills).';
COMMENT ON COLUMN estatisticas_jogador_partida.abates_triplos IS 'Abates triplos (triple kills).';
COMMENT ON COLUMN estatisticas_jogador_partida.abates_quadruplos IS 'Abates quádruplos (quadra kills).';
COMMENT ON COLUMN estatisticas_jogador_partida.pentakills IS 'Pentakills.';
COMMENT ON COLUMN estatisticas_jogador_partida.maior_sequencia_abates IS 'Maior sequência de abates sem morrer (killing spree).';
COMMENT ON COLUMN estatisticas_jogador_partida.abates_solo IS 'Abates solo (sem ajuda de aliados). NULL se a Riot não informou.';
COMMENT ON COLUMN estatisticas_jogador_partida.primeiro_sangue_abate IS 'true se o jogador fez o primeiro abate do jogo (first blood). Para contar first bloods de um jogador, some os jogos em que isto é true.';
COMMENT ON COLUMN estatisticas_jogador_partida.primeiro_sangue_assistencia IS 'true se o jogador deu assistência no primeiro abate do jogo.';
COMMENT ON COLUMN estatisticas_jogador_partida.primeira_torre_abate IS 'true se o jogador deu o golpe final na primeira torre do jogo.';
COMMENT ON COLUMN estatisticas_jogador_partida.primeira_torre_assistencia IS 'true se o jogador ajudou a destruir a primeira torre do jogo.';
COMMENT ON COLUMN estatisticas_jogador_partida.torres_destruidas IS 'Torres em que o jogador deu o golpe final.';
COMMENT ON COLUMN estatisticas_jogador_partida.placas_torre IS 'Placas de torre (turret plates) conquistadas. NULL se a Riot não informou.';
COMMENT ON COLUMN estatisticas_jogador_partida.objetivos_roubados IS 'Objetivos épicos roubados (smite steal de dragão, Barão etc.).';
COMMENT ON COLUMN estatisticas_jogador_partida.participacao_abates IS 'Participação em abates: (abates + assistências) / abates do time, entre 0 e 1. NULL se a Riot não informou.';
COMMENT ON COLUMN estatisticas_jogador_partida.vantagem_maxima_cs IS 'Maior vantagem de CS sobre o oponente direto de rota durante o jogo. NULL se a Riot não informou.';
COMMENT ON COLUMN estatisticas_jogador_partida.tempo_morto_segundos IS 'Tempo total morto, em segundos.';
COMMENT ON COLUMN estatisticas_jogador_partida.itens IS 'IDs dos itens no inventário final, sem slots vazios (referenciam itens.id). Use list_contains(itens, id).';
COMMENT ON COLUMN estatisticas_jogador_partida.trinket IS 'ID do trinket (amuleto) final (referencia itens.id).';
COMMENT ON COLUMN estatisticas_jogador_partida.runa_principal IS 'Runa principal (keystone), em inglês, ex.: ''Conqueror'', ''Grasp of the Undying''.';
COMMENT ON COLUMN estatisticas_jogador_partida.arvore_primaria IS 'Árvore de runas primária, em inglês: ''Precision'', ''Domination'', ''Sorcery'', ''Resolve'', ''Inspiration''.';
COMMENT ON COLUMN estatisticas_jogador_partida.arvore_secundaria IS 'Árvore de runas secundária, mesmos valores de arvore_primaria.';
COMMENT ON COLUMN estatisticas_jogador_partida.feiticos IS 'Feitiços de invocador, em inglês, ex.: [''Flash'', ''Teleport'']. Use list_contains(feiticos, ''Ignite'').';
