-- Schema do cblolz.duckdb. Nomes de tabelas, colunas e valores de categoria em inglês; COMMENTs em
-- português. Os COMMENTs vão para o prompt do LLM: descrevem o significado, a unidade e os valores
-- possíveis de cada coluna, e traduzem os termos que o usuário usa nas perguntas. Um teste falha se
-- alguma coluna ficar sem COMMENT.
-- Regra do arquivo: cada comando termina com ";" no fim da linha, e nenhum texto de COMMENT usa ";".

CREATE TABLE teams (
  id INTEGER PRIMARY KEY,
  name VARCHAR NOT NULL,
  short_name VARCHAR,
  country VARCHAR,
  organization VARCHAR NOT NULL,
  leaguepedia_page VARCHAR NOT NULL UNIQUE
);
COMMENT ON TABLE teams IS 'Times que jogaram a liga, um por página do Leaguepedia. Um mesmo clube pode ter mais de um time ao longo do ano: Isurus Estral (splits 1 e 2) e Isurus (split 3) são a organização ''Isurus''. Para perguntas sobre um clube no ano todo, agrupe por organization.';
COMMENT ON COLUMN teams.id IS 'Identificador interno do time.';
COMMENT ON COLUMN teams.name IS 'Nome do time, ex.: ''LOUD'', ''paiN Gaming'', ''FURIA'', ''Vivo Keyd Stars''. Compare com ILIKE para tolerar variações de grafia.';
COMMENT ON COLUMN teams.short_name IS 'Sigla oficial, ex.: ''LOUD'', ''PAIN'', ''FUR'', ''VKS'', ''RED'', ''FX'', ''LEV''.';
COMMENT ON COLUMN teams.country IS 'País da organização, em inglês: ''Brazil'' ou ''Argentina''.';
COMMENT ON COLUMN teams.organization IS 'Clube (organização) a que o time pertence. Igual a name, exceto quando o clube jogou com mais de um nome: ''Isurus'' reúne ''Isurus Estral'' e ''Isurus''. Use organization para totais de um clube no ano, ex.: WHERE t.organization ILIKE ''isurus''.';
COMMENT ON COLUMN teams.leaguepedia_page IS 'Título da página do time no Leaguepedia (lol.fandom.com).';

CREATE TABLE players (
  id INTEGER PRIMARY KEY,
  nickname VARCHAR NOT NULL,
  real_name VARCHAR,
  country VARCHAR,
  birth_date DATE,
  main_role VARCHAR,
  leaguepedia_page VARCHAR NOT NULL UNIQUE
);
COMMENT ON TABLE players IS 'Jogadores profissionais que atuaram em pelo menos um jogo.';
COMMENT ON COLUMN players.id IS 'Identificador interno do jogador.';
COMMENT ON COLUMN players.nickname IS 'Nick do jogador, ex.: ''tinowns'', ''Robo'', ''Route''. Compare com ILIKE, pois a grafia de maiúsculas varia.';
COMMENT ON COLUMN players.real_name IS 'Nome completo do jogador.';
COMMENT ON COLUMN players.country IS 'País de nascimento, em inglês, ex.: ''Brazil'', ''Argentina'', ''South Korea''.';
COMMENT ON COLUMN players.birth_date IS 'Data de nascimento.';
COMMENT ON COLUMN players.main_role IS 'Função (rota) mais jogada nestes dados: ''top'' (topo), ''jungle'' (caçador/selva), ''mid'' (meio), ''adc'' (atirador/bot) ou ''support'' (suporte).';
COMMENT ON COLUMN players.leaguepedia_page IS 'Título da página do jogador no Leaguepedia, estável mesmo se ele trocar de nick.';

CREATE TABLE champions (
  id INTEGER PRIMARY KEY,
  ddragon_key VARCHAR NOT NULL,
  name VARCHAR NOT NULL,
  title VARCHAR,
  classes VARCHAR[]
);
COMMENT ON TABLE champions IS 'Campeões de League of Legends, segundo o Data Dragon da Riot.';
COMMENT ON COLUMN champions.id IS 'Identificador numérico do campeão na Riot.';
COMMENT ON COLUMN champions.ddragon_key IS 'Chave técnica sem espaços nem apóstrofos, ex.: ''KSante'', ''MonkeyKing''.';
COMMENT ON COLUMN champions.name IS 'Nome do campeão como aparece no jogo, ex.: ''K''''Sante'', ''Wukong'', ''Kai''''Sa''. É o mesmo valor de player_game_stats.champion.';
COMMENT ON COLUMN champions.title IS 'Título do campeão em português, ex.: ''o Orgulho de Nazumah''.';
COMMENT ON COLUMN champions.classes IS 'Classes do campeão, em inglês: ''Fighter'' (lutador), ''Tank'' (tanque), ''Mage'' (mago), ''Assassin'' (assassino), ''Marksman'' (atirador), ''Support'' (suporte). Use list_contains(classes, ''Tank'').';

CREATE TABLE items (
  id INTEGER PRIMARY KEY,
  name_pt VARCHAR NOT NULL,
  name_en VARCHAR,
  total_cost INTEGER
);
COMMENT ON TABLE items IS 'Itens de League of Legends, segundo o Data Dragon da Riot (versão mais recente de cada item entre os patches jogados).';
COMMENT ON COLUMN items.id IS 'Identificador numérico do item na Riot. É o valor guardado em player_game_stats.items e player_game_stats.trinket.';
COMMENT ON COLUMN items.name_pt IS 'Nome do item em português, ex.: ''Gume do Infinito''.';
COMMENT ON COLUMN items.name_en IS 'Nome do item em inglês, ex.: ''Infinity Edge''. Muitos jogadores usam o nome em inglês.';
COMMENT ON COLUMN items.total_cost IS 'Preço total do item em ouro.';

CREATE TABLE games (
  id VARCHAR PRIMARY KEY,
  series_id VARCHAR NOT NULL,
  game_in_series INTEGER NOT NULL,
  best_of INTEGER,
  league VARCHAR NOT NULL,
  tournament VARCHAR NOT NULL,
  year INTEGER NOT NULL,
  split INTEGER NOT NULL,
  playoffs BOOLEAN NOT NULL,
  round_name VARCHAR,
  start_time_utc TIMESTAMP NOT NULL,
  patch VARCHAR,
  game_version VARCHAR,
  duration_seconds INTEGER NOT NULL,
  blue_team_id INTEGER NOT NULL REFERENCES teams (id),
  red_team_id INTEGER NOT NULL REFERENCES teams (id),
  winner_team_id INTEGER NOT NULL REFERENCES teams (id)
);
COMMENT ON TABLE games IS 'Uma linha por jogo (mapa). Uma série (confronto) melhor de 3 ou 5 tem vários jogos com o mesmo series_id.';
COMMENT ON COLUMN games.id IS 'Identificador do jogo na Riot, ex.: ''LOLTMNT01_191597''.';
COMMENT ON COLUMN games.series_id IS 'Identificador da série (confronto) a que o jogo pertence.';
COMMENT ON COLUMN games.game_in_series IS 'Número do jogo dentro da série: 1, 2, 3...';
COMMENT ON COLUMN games.best_of IS 'Formato da série: 1, 3 ou 5 (melhor de N).';
COMMENT ON COLUMN games.league IS 'Liga. Em 2025 o CBLOL não existiu: a liga brasileira foi a ''LTA South'' (LTA Sul). Perguntas sobre ''CBLOL 2025'' se referem a league = ''LTA South''.';
COMMENT ON COLUMN games.tournament IS 'Nome do torneio, ex.: ''LTA South 2025 Split 2'', ''LTA South 2025 Split 2 Playoffs''.';
COMMENT ON COLUMN games.year IS 'Ano da temporada, ex.: 2025.';
COMMENT ON COLUMN games.split IS 'Número do split: 1, 2 ou 3. Inclui os playoffs do split: "split 2" é split = 2 (fase regular e playoffs). Para separar as fases, use playoffs.';
COMMENT ON COLUMN games.playoffs IS 'true para jogos de playoffs (mata-mata), false para a fase regular. Vale para todos os splits: "sem os playoffs" é NOT playoffs. O split 1 não tem playoffs no banco (foi só fase de grupos).';
COMMENT ON COLUMN games.round_name IS 'Rodada segundo o Leaguepedia, ex.: ''Week 3'', ''Round 1'', ''Finals''. ''Round N'' pode ser fase de grupos ou playoffs: para saber a fase, use playoffs.';
COMMENT ON COLUMN games.start_time_utc IS 'Início do jogo em UTC. Horário de Brasília = UTC - 3 horas.';
COMMENT ON COLUMN games.patch IS 'Patch no padrão do Leaguepedia, ex.: ''25.S1.2'', ''25.10''.';
COMMENT ON COLUMN games.game_version IS 'Versão do cliente do jogo segundo a Riot, ex.: ''15.2.652.6393''.';
COMMENT ON COLUMN games.duration_seconds IS 'Duração do jogo em segundos. Divida por 60.0 para minutos.';
COMMENT ON COLUMN games.blue_team_id IS 'Time do lado azul (referencia teams.id).';
COMMENT ON COLUMN games.red_team_id IS 'Time do lado vermelho (referencia teams.id).';
COMMENT ON COLUMN games.winner_team_id IS 'Time vencedor do jogo (referencia teams.id).';

CREATE TABLE team_game_stats (
  game_id VARCHAR NOT NULL REFERENCES games (id),
  team_id INTEGER NOT NULL REFERENCES teams (id),
  opponent_team_id INTEGER NOT NULL REFERENCES teams (id),
  side VARCHAR NOT NULL,
  win BOOLEAN NOT NULL,
  kills INTEGER NOT NULL,
  deaths INTEGER NOT NULL,
  assists INTEGER NOT NULL,
  gold INTEGER NOT NULL,
  towers INTEGER NOT NULL,
  inhibitors INTEGER NOT NULL,
  dragons INTEGER NOT NULL,
  elder_dragons INTEGER NOT NULL,
  dragon_soul VARCHAR,
  barons INTEGER NOT NULL,
  rift_heralds INTEGER NOT NULL,
  void_grubs INTEGER NOT NULL,
  atakhans INTEGER NOT NULL,
  first_blood BOOLEAN NOT NULL,
  first_tower BOOLEAN NOT NULL,
  first_dragon BOOLEAN NOT NULL,
  first_baron BOOLEAN NOT NULL,
  first_inhibitor BOOLEAN NOT NULL,
  PRIMARY KEY (game_id, team_id)
);
COMMENT ON TABLE team_game_stats IS 'Estatísticas de time por jogo: uma linha por time por jogo (2 por jogo). Use esta tabela para perguntas sobre times: vitórias, objetivos, first blood do time etc.';
COMMENT ON COLUMN team_game_stats.game_id IS 'Jogo (referencia games.id).';
COMMENT ON COLUMN team_game_stats.team_id IS 'Time desta linha (referencia teams.id).';
COMMENT ON COLUMN team_game_stats.opponent_team_id IS 'Time adversário no jogo (referencia teams.id).';
COMMENT ON COLUMN team_game_stats.side IS 'Lado do mapa: ''blue'' (azul) ou ''red'' (vermelho).';
COMMENT ON COLUMN team_game_stats.win IS 'true se este time venceu o jogo.';
COMMENT ON COLUMN team_game_stats.kills IS 'Abates de campeões do time (igual às mortes do adversário). Pode ser 1 a mais que a soma dos abates dos jogadores quando um inimigo morre executado (por torre ou tropa). Para responder quantos abates um time fez, some player_game_stats.kills dos jogadores do time: é o número que sites como gol.gg mostram.';
COMMENT ON COLUMN team_game_stats.deaths IS 'Mortes de campeões do time, incluindo as execuções (morte para torre ou tropa).';
COMMENT ON COLUMN team_game_stats.assists IS 'Soma das assistências dos jogadores do time.';
COMMENT ON COLUMN team_game_stats.gold IS 'Ouro total ganho pelo time.';
COMMENT ON COLUMN team_game_stats.towers IS 'Torres destruídas pelo time.';
COMMENT ON COLUMN team_game_stats.inhibitors IS 'Inibidores destruídos pelo time.';
COMMENT ON COLUMN team_game_stats.dragons IS 'Dragões elementais abatidos (sem contar o Dragão Ancião).';
COMMENT ON COLUMN team_game_stats.elder_dragons IS 'Dragões Anciões abatidos.';
COMMENT ON COLUMN team_game_stats.dragon_soul IS 'Alma de dragão conquistada pelo time (4 dragões elementais), em inglês: ''Infernal'' (infernal), ''Mountain'' (montanha), ''Ocean'' (oceano), ''Cloud'' (nuvens), ''Hextech'' (hextec), ''Chemtech'' (quimtec). NULL se o time não pegou alma.';
COMMENT ON COLUMN team_game_stats.barons IS 'Barões (Baron Nashor) abatidos.';
COMMENT ON COLUMN team_game_stats.rift_heralds IS 'Arautos do Vale (Rift Herald) abatidos.';
COMMENT ON COLUMN team_game_stats.void_grubs IS 'Vastilarvas (Void Grubs) abatidas.';
COMMENT ON COLUMN team_game_stats.atakhans IS 'Atakhans abatidos.';
COMMENT ON COLUMN team_game_stats.first_blood IS 'true se o time fez o primeiro abate (first blood) do jogo.';
COMMENT ON COLUMN team_game_stats.first_tower IS 'true se o time destruiu a primeira torre do jogo.';
COMMENT ON COLUMN team_game_stats.first_dragon IS 'true se o time abateu o primeiro dragão do jogo.';
COMMENT ON COLUMN team_game_stats.first_baron IS 'true se o time abateu o primeiro Barão do jogo.';
COMMENT ON COLUMN team_game_stats.first_inhibitor IS 'true se o time destruiu o primeiro inibidor do jogo.';

CREATE TABLE player_game_stats (
  game_id VARCHAR NOT NULL REFERENCES games (id),
  player_id INTEGER NOT NULL REFERENCES players (id),
  team_id INTEGER NOT NULL REFERENCES teams (id),
  opponent_team_id INTEGER NOT NULL REFERENCES teams (id),
  role VARCHAR NOT NULL,
  side VARCHAR NOT NULL,
  win BOOLEAN NOT NULL,
  champion_id INTEGER NOT NULL REFERENCES champions (id),
  champion VARCHAR NOT NULL,
  kills INTEGER NOT NULL,
  deaths INTEGER NOT NULL,
  assists INTEGER NOT NULL,
  gold INTEGER NOT NULL,
  gold_spent INTEGER NOT NULL,
  cs INTEGER NOT NULL,
  jungle_cs INTEGER NOT NULL,
  champion_level INTEGER NOT NULL,
  damage_to_champions INTEGER NOT NULL,
  physical_damage_to_champions INTEGER NOT NULL,
  magic_damage_to_champions INTEGER NOT NULL,
  true_damage_to_champions INTEGER NOT NULL,
  total_damage INTEGER NOT NULL,
  damage_taken INTEGER NOT NULL,
  damage_mitigated INTEGER NOT NULL,
  damage_to_towers INTEGER NOT NULL,
  damage_to_objectives INTEGER NOT NULL,
  healing INTEGER NOT NULL,
  ally_healing INTEGER NOT NULL,
  ally_shielding INTEGER NOT NULL,
  cc_time_seconds INTEGER NOT NULL,
  vision_score INTEGER NOT NULL,
  wards_placed INTEGER NOT NULL,
  wards_killed INTEGER NOT NULL,
  control_wards_bought INTEGER NOT NULL,
  double_kills INTEGER NOT NULL,
  triple_kills INTEGER NOT NULL,
  quadra_kills INTEGER NOT NULL,
  penta_kills INTEGER NOT NULL,
  largest_killing_spree INTEGER NOT NULL,
  solo_kills INTEGER,
  first_blood_kill BOOLEAN NOT NULL,
  first_blood_assist BOOLEAN NOT NULL,
  first_tower_kill BOOLEAN NOT NULL,
  first_tower_assist BOOLEAN NOT NULL,
  turret_kills INTEGER NOT NULL,
  turret_plates INTEGER,
  objectives_stolen INTEGER NOT NULL,
  kill_participation DOUBLE,
  max_cs_advantage INTEGER,
  time_dead_seconds INTEGER NOT NULL,
  items INTEGER[] NOT NULL,
  trinket INTEGER,
  keystone VARCHAR,
  primary_rune_tree VARCHAR,
  secondary_rune_tree VARCHAR,
  summoner_spells VARCHAR[],
  PRIMARY KEY (game_id, player_id)
);
COMMENT ON TABLE player_game_stats IS 'Estatísticas de jogador por jogo: uma linha por jogador por jogo (10 por jogo). Use esta tabela para perguntas sobre jogadores e campeões: KDA, first bloods, dano, visão, pentakills etc.';
COMMENT ON COLUMN player_game_stats.game_id IS 'Jogo (referencia games.id).';
COMMENT ON COLUMN player_game_stats.player_id IS 'Jogador (referencia players.id).';
COMMENT ON COLUMN player_game_stats.team_id IS 'Time do jogador neste jogo (referencia teams.id).';
COMMENT ON COLUMN player_game_stats.opponent_team_id IS 'Time adversário neste jogo (referencia teams.id).';
COMMENT ON COLUMN player_game_stats.role IS 'Função (rota) no jogo: ''top'' (topo), ''jungle'' (caçador/selva), ''mid'' (meio), ''adc'' (atirador/bot) ou ''support'' (suporte).';
COMMENT ON COLUMN player_game_stats.side IS 'Lado do mapa: ''blue'' (azul) ou ''red'' (vermelho).';
COMMENT ON COLUMN player_game_stats.win IS 'true se o time do jogador venceu o jogo.';
COMMENT ON COLUMN player_game_stats.champion_id IS 'Campeão jogado (referencia champions.id).';
COMMENT ON COLUMN player_game_stats.champion IS 'Nome do campeão jogado, ex.: ''Azir'', ''K''''Sante''. Igual a champions.name.';
COMMENT ON COLUMN player_game_stats.kills IS 'Abates (kills).';
COMMENT ON COLUMN player_game_stats.deaths IS 'Mortes (deaths).';
COMMENT ON COLUMN player_game_stats.assists IS 'Assistências (assists). KDA = (kills + assists) / deaths, tratando deaths = 0 como 1.';
COMMENT ON COLUMN player_game_stats.gold IS 'Ouro ganho no jogo.';
COMMENT ON COLUMN player_game_stats.gold_spent IS 'Ouro gasto no jogo.';
COMMENT ON COLUMN player_game_stats.cs IS 'Creep score: tropas + monstros neutros abatidos.';
COMMENT ON COLUMN player_game_stats.jungle_cs IS 'Monstros neutros (selva) abatidos, já incluídos em cs.';
COMMENT ON COLUMN player_game_stats.champion_level IS 'Nível do campeão no fim do jogo (1 a 18).';
COMMENT ON COLUMN player_game_stats.damage_to_champions IS 'Dano total causado a campeões inimigos.';
COMMENT ON COLUMN player_game_stats.physical_damage_to_champions IS 'Parte física do dano a campeões.';
COMMENT ON COLUMN player_game_stats.magic_damage_to_champions IS 'Parte mágica do dano a campeões.';
COMMENT ON COLUMN player_game_stats.true_damage_to_champions IS 'Parte de dano verdadeiro do dano a campeões.';
COMMENT ON COLUMN player_game_stats.total_damage IS 'Dano total causado a tudo (campeões, tropas, monstros, estruturas).';
COMMENT ON COLUMN player_game_stats.damage_taken IS 'Dano total recebido.';
COMMENT ON COLUMN player_game_stats.damage_mitigated IS 'Dano recebido que foi mitigado (absorvido por resistências, escudos etc.).';
COMMENT ON COLUMN player_game_stats.damage_to_towers IS 'Dano causado a torres.';
COMMENT ON COLUMN player_game_stats.damage_to_objectives IS 'Dano causado a objetivos (dragões, Barão, Arauto, torres).';
COMMENT ON COLUMN player_game_stats.healing IS 'Cura total realizada.';
COMMENT ON COLUMN player_game_stats.ally_healing IS 'Cura realizada em aliados.';
COMMENT ON COLUMN player_game_stats.ally_shielding IS 'Escudo concedido a aliados.';
COMMENT ON COLUMN player_game_stats.cc_time_seconds IS 'Tempo, em segundos, de controle de grupo (CC) aplicado em inimigos.';
COMMENT ON COLUMN player_game_stats.vision_score IS 'Placar de visão (vision score).';
COMMENT ON COLUMN player_game_stats.wards_placed IS 'Sentinelas (wards) colocadas.';
COMMENT ON COLUMN player_game_stats.wards_killed IS 'Sentinelas inimigas destruídas.';
COMMENT ON COLUMN player_game_stats.control_wards_bought IS 'Sentinelas de controle (control wards) compradas.';
COMMENT ON COLUMN player_game_stats.double_kills IS 'Abates duplos (double kills).';
COMMENT ON COLUMN player_game_stats.triple_kills IS 'Abates triplos (triple kills).';
COMMENT ON COLUMN player_game_stats.quadra_kills IS 'Abates quádruplos (quadra kills).';
COMMENT ON COLUMN player_game_stats.penta_kills IS 'Pentakills.';
COMMENT ON COLUMN player_game_stats.largest_killing_spree IS 'Maior sequência de abates sem morrer (killing spree).';
COMMENT ON COLUMN player_game_stats.solo_kills IS 'Abates solo (sem ajuda de aliados). NULL se a Riot não informou.';
COMMENT ON COLUMN player_game_stats.first_blood_kill IS 'true se o jogador fez o primeiro abate do jogo (first blood). Para contar first bloods de um jogador, some os jogos em que isto é true.';
COMMENT ON COLUMN player_game_stats.first_blood_assist IS 'true se o jogador deu assistência no primeiro abate do jogo.';
COMMENT ON COLUMN player_game_stats.first_tower_kill IS 'true se o jogador deu o golpe final na primeira torre do jogo.';
COMMENT ON COLUMN player_game_stats.first_tower_assist IS 'true se o jogador ajudou a destruir a primeira torre do jogo.';
COMMENT ON COLUMN player_game_stats.turret_kills IS 'Torres em que o jogador deu o golpe final.';
COMMENT ON COLUMN player_game_stats.turret_plates IS 'Placas de torre (turret plates) conquistadas. NULL se a Riot não informou.';
COMMENT ON COLUMN player_game_stats.objectives_stolen IS 'Objetivos épicos roubados (smite steal de dragão, Barão etc.).';
COMMENT ON COLUMN player_game_stats.kill_participation IS 'Participação em abates: (kills + assists) / abates do time, entre 0 e 1. NULL se a Riot não informou.';
COMMENT ON COLUMN player_game_stats.max_cs_advantage IS 'Maior vantagem de CS sobre o oponente direto de rota durante o jogo. NULL se a Riot não informou.';
COMMENT ON COLUMN player_game_stats.time_dead_seconds IS 'Tempo total morto, em segundos.';
COMMENT ON COLUMN player_game_stats.items IS 'IDs dos itens no inventário final, sem slots vazios (referenciam items.id). Use list_contains(items, id).';
COMMENT ON COLUMN player_game_stats.trinket IS 'ID do trinket (amuleto) final (referencia items.id).';
COMMENT ON COLUMN player_game_stats.keystone IS 'Runa principal (keystone), em inglês, ex.: ''Conqueror'', ''Grasp of the Undying''.';
COMMENT ON COLUMN player_game_stats.primary_rune_tree IS 'Árvore de runas primária, em inglês: ''Precision'', ''Domination'', ''Sorcery'', ''Resolve'', ''Inspiration''.';
COMMENT ON COLUMN player_game_stats.secondary_rune_tree IS 'Árvore de runas secundária, mesmos valores de primary_rune_tree.';
COMMENT ON COLUMN player_game_stats.summoner_spells IS 'Feitiços de invocador, em inglês, ex.: [''Flash'', ''Teleport'']. Use list_contains(summoner_spells, ''Ignite'').';

CREATE TABLE picks_bans (
  game_id VARCHAR NOT NULL REFERENCES games (id),
  draft_order INTEGER NOT NULL,
  action VARCHAR NOT NULL,
  draft_phase INTEGER NOT NULL,
  team_id INTEGER NOT NULL REFERENCES teams (id),
  side VARCHAR NOT NULL,
  champion_id INTEGER REFERENCES champions (id),
  champion VARCHAR,
  role VARCHAR,
  player_id INTEGER REFERENCES players (id),
  PRIMARY KEY (game_id, draft_order)
);
COMMENT ON TABLE picks_bans IS 'Draft (seleção de campeões): uma linha por ação, 20 por jogo (10 bans e 10 picks), na ordem oficial do draft profissional. Ordem: 1 a 6 bans alternados começando pelo azul, 7 a 12 picks (azul 7, vermelho 8 e 9, azul 10 e 11, vermelho 12), 13 a 16 bans (vermelho 13, azul 14, vermelho 15, azul 16), 17 a 20 picks (vermelho 17, azul 18 e 19, vermelho 20). Para contar picks também se pode usar player_game_stats (um campeão jogado = um pick).';
COMMENT ON COLUMN picks_bans.game_id IS 'Jogo (referencia games.id).';
COMMENT ON COLUMN picks_bans.draft_order IS 'Posição da ação no draft, de 1 a 20. O primeiro pick do jogo (first pick) é draft_order = 7, sempre do lado azul. A primeira escolha de cada time é o menor draft_order com action = ''pick'' daquele time.';
COMMENT ON COLUMN picks_bans.action IS 'Tipo da ação: ''ban'' (banimento) ou ''pick'' (escolha).';
COMMENT ON COLUMN picks_bans.draft_phase IS 'Fase do draft: 1 (draft_order 1 a 12: 3 bans e 3 picks de cada time) ou 2 (draft_order 13 a 20: 2 bans e 2 picks de cada time).';
COMMENT ON COLUMN picks_bans.team_id IS 'Time que fez a ação (referencia teams.id).';
COMMENT ON COLUMN picks_bans.side IS 'Lado do time que fez a ação: ''blue'' (azul) ou ''red'' (vermelho).';
COMMENT ON COLUMN picks_bans.champion_id IS 'Campeão escolhido ou banido (referencia champions.id). NULL quando o time perdeu o ban (não baniu ninguém).';
COMMENT ON COLUMN picks_bans.champion IS 'Nome do campeão, igual a champions.name. NULL quando o time perdeu o ban. Para contar bans de um campeão: WHERE action = ''ban'' AND champion = ''Azir''.';
COMMENT ON COLUMN picks_bans.role IS 'Só em picks: função de quem jogou o campeão, ''top'', ''jungle'', ''mid'', ''adc'' ou ''support''. NULL em bans.';
COMMENT ON COLUMN picks_bans.player_id IS 'Só em picks: jogador que jogou o campeão (referencia players.id). NULL em bans.';

CREATE TABLE game_events (
  game_id VARCHAR NOT NULL REFERENCES games (id),
  game_time_seconds INTEGER NOT NULL,
  event_type VARCHAR NOT NULL,
  subtype VARCHAR,
  team_id INTEGER NOT NULL REFERENCES teams (id),
  player_id INTEGER REFERENCES players (id),
  victim_player_id INTEGER REFERENCES players (id),
  assisting_player_ids INTEGER[] NOT NULL,
  lane VARCHAR,
  first_blood BOOLEAN NOT NULL,
  bounty_gold INTEGER,
  shutdown_gold INTEGER,
  position_x INTEGER,
  position_y INTEGER
);
COMMENT ON TABLE game_events IS 'Eventos importantes de cada jogo, com o momento em que aconteceram (da timeline da Riot): abates de campeão, objetivos épicos, torres, inibidores e placas. Use para perguntas com tempo (antes dos 15 minutos, primeiro Barão, abate mais rápido) ou sobre quem matou quem. Totais por jogo já estão em team_game_stats e player_game_stats. Sentinelas, subidas de nível e habilidades não estão no banco.';
COMMENT ON COLUMN game_events.game_id IS 'Jogo (referencia games.id).';
COMMENT ON COLUMN game_events.game_time_seconds IS 'Momento do evento, em segundos de jogo desde o início. Ex.: antes dos 15 minutos = game_time_seconds < 900.';
COMMENT ON COLUMN game_events.event_type IS 'Tipo do evento: ''kill'' (abate de campeão), ''dragon'' (dragão, inclusive Ancião), ''baron'' (Barão), ''rift_herald'' (Arauto), ''void_grub'' (vastilarva), ''atakhan'' (Atakhan), ''tower'' (torre), ''inhibitor'' (inibidor) ou ''turret_plate'' (placa de torre).';
COMMENT ON COLUMN game_events.subtype IS 'Detalhe do evento. Para ''dragon'': ''Infernal'', ''Mountain'' (montanha), ''Ocean'' (oceano), ''Cloud'' (nuvens), ''Hextech'', ''Chemtech'' ou ''Elder'' (Ancião). Para ''tower'': ''outer'' (primeira torre da rota), ''inner'' (segunda), ''base'' (torre do inibidor) ou ''nexus''. NULL nos demais.';
COMMENT ON COLUMN game_events.team_id IS 'Time que fez o evento: quem matou, abateu o objetivo ou destruiu a estrutura (referencia teams.id). Em placas e estruturas destruídas por tropas também é o time que ganhou.';
COMMENT ON COLUMN game_events.player_id IS 'Jogador que deu o golpe final (referencia players.id). NULL quando não foi um jogador: abate por execução (vítima morta por torre ou tropa) ou estrutura destruída por tropas.';
COMMENT ON COLUMN game_events.victim_player_id IS 'Só em ''kill'': jogador abatido (referencia players.id). NULL nos demais.';
COMMENT ON COLUMN game_events.assisting_player_ids IS 'Lista de players.id de quem deu assistência no evento (lista vazia se ninguém). É uma lista: para filtrar use list_contains(assisting_player_ids, p.id), ex.: abates com assistência do jogador = WHERE event_type = ''kill'' AND list_contains(e.assisting_player_ids, p.id). Para contar assistências por jogador, abra a lista com unnest numa subconsulta e agrupe fora dela (o DuckDB não aceita GROUP BY no mesmo SELECT do unnest): SELECT a.player_id, count(*) FROM (SELECT unnest(assisting_player_ids) AS player_id FROM game_events WHERE event_type = ''kill'') a GROUP BY a.player_id. Nunca compare a lista com = nem use IN direto nela.';
COMMENT ON COLUMN game_events.lane IS 'Rota da estrutura em ''tower'', ''inhibitor'' e ''turret_plate'': ''top'' (topo), ''mid'' (meio) ou ''bot'' (inferior). As torres do nexus ficam como ''mid''. NULL nos demais.';
COMMENT ON COLUMN game_events.first_blood IS 'true só no abate que foi o primeiro do jogo (first blood). false em todos os outros eventos.';
COMMENT ON COLUMN game_events.bounty_gold IS 'Só em ''kill'': ouro da recompensa pelo abate. NULL nos demais.';
COMMENT ON COLUMN game_events.shutdown_gold IS 'Só em ''kill'': ouro extra de shutdown (encerrar a sequência de um inimigo que estava fortalecido), 0 quando não houve. NULL nos demais.';
COMMENT ON COLUMN game_events.position_x IS 'Coordenada X do evento no mapa (0 a cerca de 15000, da base azul à base vermelha). NULL se a Riot não informou.';
COMMENT ON COLUMN game_events.position_y IS 'Coordenada Y do evento no mapa (0 a cerca de 15000). NULL se a Riot não informou.';

CREATE TABLE player_frames (
  game_id VARCHAR NOT NULL REFERENCES games (id),
  player_id INTEGER NOT NULL REFERENCES players (id),
  team_id INTEGER NOT NULL REFERENCES teams (id),
  role VARCHAR NOT NULL,
  minute INTEGER NOT NULL,
  total_gold INTEGER NOT NULL,
  current_gold INTEGER NOT NULL,
  xp INTEGER NOT NULL,
  level INTEGER NOT NULL,
  cs INTEGER NOT NULL,
  jungle_cs INTEGER NOT NULL,
  damage_to_champions INTEGER NOT NULL,
  PRIMARY KEY (game_id, player_id, minute)
);
COMMENT ON TABLE player_frames IS 'Estado de cada jogador minuto a minuto (da timeline da Riot): uma linha por jogador por minuto completo de jogo, do minuto 0 ao último minuto completo. Os valores são acumulados até aquele minuto. O estado no fim do jogo está em player_game_stats. Diferença de ouro aos 15 minutos contra o oponente de rota: junte a tabela com ela mesma pelo mesmo game_id, minute e role, com times diferentes, ex.: SELECT a.player_id, a.total_gold - b.total_gold FROM player_frames a JOIN player_frames b ON b.game_id = a.game_id AND b.minute = a.minute AND b.role = a.role AND b.team_id <> a.team_id WHERE a.minute = 15. Jogos que acabaram antes do minuto pedido não têm a linha.';
COMMENT ON COLUMN player_frames.game_id IS 'Jogo (referencia games.id).';
COMMENT ON COLUMN player_frames.player_id IS 'Jogador (referencia players.id).';
COMMENT ON COLUMN player_frames.team_id IS 'Time do jogador neste jogo (referencia teams.id).';
COMMENT ON COLUMN player_frames.role IS 'Função do jogador neste jogo: ''top'', ''jungle'', ''mid'', ''adc'' ou ''support''. Igual a player_game_stats.role.';
COMMENT ON COLUMN player_frames.minute IS 'Minuto de jogo, a partir de 0 (início). Ex.: minute = 15 é o estado aos 15:00.';
COMMENT ON COLUMN player_frames.total_gold IS 'Ouro total ganho até este minuto (inclui o ouro já gasto). É a base de ''diferença de ouro'' (gold diff).';
COMMENT ON COLUMN player_frames.current_gold IS 'Ouro não gasto que o jogador tinha naquele minuto.';
COMMENT ON COLUMN player_frames.xp IS 'Experiência acumulada até este minuto. Base de ''diferença de XP''.';
COMMENT ON COLUMN player_frames.level IS 'Nível do campeão naquele minuto (1 a 18).';
COMMENT ON COLUMN player_frames.cs IS 'Creep score até este minuto: tropas + monstros neutros. Base de ''diferença de CS''.';
COMMENT ON COLUMN player_frames.jungle_cs IS 'Monstros neutros (selva) abatidos até este minuto, já incluídos em cs.';
COMMENT ON COLUMN player_frames.damage_to_champions IS 'Dano a campeões inimigos acumulado até este minuto.';

CREATE TABLE item_purchases (
  game_id VARCHAR NOT NULL REFERENCES games (id),
  player_id INTEGER NOT NULL REFERENCES players (id),
  team_id INTEGER NOT NULL REFERENCES teams (id),
  game_time_seconds INTEGER NOT NULL,
  item_id INTEGER NOT NULL REFERENCES items (id)
);
COMMENT ON TABLE item_purchases IS 'Compras de itens: uma linha por item comprado, com o momento da compra (da timeline da Riot). Compras desfeitas na loja (undo) já foram removidas. Inclui consumíveis (poções, sentinelas de controle) e trocas de trinket. O nome do item está em items: JOIN items i ON i.id = c.item_id e filtre por i.name_pt ou i.name_en. Inventário final em player_game_stats.items. Vendas de itens, itens destruídos e itens consumidos NÃO estão no banco: perguntas sobre venda de itens não têm resposta aqui, então diga isso em vez de estimar.';
COMMENT ON COLUMN item_purchases.game_id IS 'Jogo (referencia games.id).';
COMMENT ON COLUMN item_purchases.player_id IS 'Jogador que comprou (referencia players.id).';
COMMENT ON COLUMN item_purchases.team_id IS 'Time do jogador neste jogo (referencia teams.id).';
COMMENT ON COLUMN item_purchases.game_time_seconds IS 'Momento da compra, em segundos de jogo. Compras na base no início do jogo ficam perto de 0.';
COMMENT ON COLUMN item_purchases.item_id IS 'Item comprado (referencia items.id).';
