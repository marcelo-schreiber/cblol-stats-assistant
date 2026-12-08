package com.cblolanalista.transform;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Builds the database from one real game (LOUD x paiN, LTA South 2025 Split 1, game 1). */
class TransformerTest {

  static final Path FIXTURE = Path.of("src/test/resources/fixtures/raw-mini");

  @TempDir Path dir;

  @Test
  void buildsEveryTableFromOneRealGame() throws Exception {
    Path db = dir.resolve("cblol.duckdb");

    Transformer.Report report = transform(FIXTURE, db);

    assertThat(report.warnings()).isZero();
    assertThat(report.rowCounts())
        .containsEntry("partidas", 1L)
        .containsEntry("times", 2L)
        .containsEntry("jogadores", 10L)
        .containsEntry("estatisticas_time_partida", 2L)
        .containsEntry("estatisticas_jogador_partida", 10L);
    assertThat(
            query(
                db,
                "SELECT p.liga, p.torneio, p.split, p.playoffs, p.melhor_de, p.duracao_segundos,"
                    + " a.nome, v.nome, w.nome FROM partidas p JOIN times a ON a.id = p.time_azul_id"
                    + " JOIN times v ON v.id = p.time_vermelho_id JOIN times w ON w.id = p.vencedor_id"))
        .containsExactly(
            List.of(
                "LTA Sul",
                "LTA South 2025 Split 1",
                "1",
                "false",
                "3",
                "2193",
                "LOUD",
                "paiN Gaming",
                "LOUD"));
  }

  @Test
  void firstBloodRolesChampionsAndPlayersComeOutRight() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    assertThat(
            query(
                db,
                "SELECT j.nick, e.funcao, e.campeao, t.nome FROM estatisticas_jogador_partida e"
                    + " JOIN jogadores j ON j.id = e.jogador_id JOIN times t ON t.id = e.time_id"
                    + " WHERE e.primeiro_sangue_abate"))
        .containsExactly(List.of("TitaN", "adc", "Corki", "paiN Gaming"));
    assertThat(
            query(
                db,
                "SELECT e.campeao, e.lado, e.venceu, j.nome_real, j.funcao_principal,"
                    + " len(e.itens) > 0, list_contains(e.feiticos, 'Flash')"
                    + " FROM estatisticas_jogador_partida e JOIN jogadores j ON j.id = e.jogador_id"
                    + " WHERE j.nick ILIKE 'tinowns'"))
        .containsExactly(List.of("Azir", "azul", "true", "Thiago Sartori", "mid", "true", "true"));
    assertThat(query(db, "SELECT campeao FROM estatisticas_jogador_partida WHERE funcao = 'top'"))
        .containsExactlyInAnyOrder(List.of("K'Sante"), List.of("Gnar"));
  }

  @Test
  void teamObjectivesUseTheTimelineForDragons() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(FIXTURE, db);

    assertThat(
            query(
                db,
                "SELECT lado, venceu, abates, mortes, dragoes, dragoes_anciao, alma_tipo, baroes,"
                    + " vastilarvas, atakhans, primeiro_sangue FROM estatisticas_time_partida"
                    + " ORDER BY lado"))
        .containsExactly(
            List.of("azul", "true", "19", "9", "3", "0", "null", "1", "2", "1", "false"),
            List.of("vermelho", "false", "9", "19", "3", "0", "null", "0", "4", "0", "true"));
  }

  @Test
  void refusesToBuildWhenLeaguepediaAndRiotDisagree() throws Exception {
    Path raw = copyFixture();
    Path players = raw.resolve("cargo/scoreboard_players.json");
    Files.writeString(players, Files.readString(players).replace("\"K'Sante\"", "\"Aatrox\""));

    assertThatThrownBy(() -> transform(raw, dir.resolve("cblol.duckdb")))
        .hasMessageContaining("LOLTMNT01_191597")
        .hasMessageContaining("Aatrox");
    assertThat(dir.resolve("cblol.duckdb")).doesNotExist();
  }

  @Test
  void organizationDefaultsToTheTeamNameAndCanGroupTeams() throws Exception {
    Path db = dir.resolve("cblol.duckdb");
    transform(
        FIXTURE, db, List.of(new TransformProperties.Organization("paiN Gaming", "paiN Org")));

    assertThat(query(db, "SELECT nome, organizacao FROM times ORDER BY nome"))
        .containsExactly(List.of("LOUD", "LOUD"), List.of("paiN Gaming", "paiN Org"));
  }

  @Test
  void rejectsOrganizationMappingsForUnknownTeams() {
    assertThatThrownBy(() ->
            transform(
                FIXTURE,
                dir.resolve("cblol.duckdb"),
                List.of(new TransformProperties.Organization("Isurus Estrall", "Isurus"))))
        .hasMessageContaining("isurus estrall");
  }

  @Test
  void unescapesHtmlFromInfoboxes() {
    assertThat(Transformer.unescapeHtml("Gabriel&nbsp;Agust&amp;n")).isEqualTo("Gabriel Agust&n");
  }

  static Transformer.Report transform(Path raw, Path db) {
    return transform(raw, db, List.of());
  }

  static Transformer.Report transform(
      Path raw, Path db, List<TransformProperties.Organization> organizations) {
    return new Transformer(
            new ObjectMapper(), new TransformProperties(raw, db, "LTA Sul", organizations))
        .run();
  }

  static List<List<String>> query(Path db, String sql) throws Exception {
    try (Connection connection = DriverManager.getConnection("jdbc:duckdb:" + db);
        Statement statement = connection.createStatement();
        ResultSet rs = statement.executeQuery(sql)) {
      List<List<String>> rows = new ArrayList<>();
      int columns = rs.getMetaData().getColumnCount();
      while (rs.next()) {
        List<String> row = new ArrayList<>();
        for (int i = 1; i <= columns; i++) {
          row.add(String.valueOf(rs.getString(i)));
        }
        rows.add(row);
      }
      return rows;
    }
  }

  private Path copyFixture() throws IOException {
    Path target = dir.resolve("raw");
    try (Stream<Path> files = Files.walk(FIXTURE)) {
      for (Path source : files.toList()) {
        Path copy = target.resolve(FIXTURE.relativize(source).toString());
        if (Files.isDirectory(source)) {
          Files.createDirectories(copy);
        } else {
          Files.copy(source, copy);
        }
      }
    }
    return target;
  }
}
