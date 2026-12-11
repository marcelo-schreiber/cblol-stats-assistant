package com.cblolz.analyst;

import com.cblolz.query.QueryException;
import com.cblolz.query.QueryFailedException;
import com.cblolz.query.QueryProblem;
import com.cblolz.query.QueryRejectedException;
import com.cblolz.query.QueryResult;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Words a query's {@link QueryProblem}s in Portuguese: for the LLM, so it can fix its SQL, and for
 * the user, a generic sentence safe to show to anyone. The query layer only says what went wrong;
 * every sentence the model or the user reads about it is here. These texts are part of the prompt:
 * changing them changes accuracy, so rerun the evals.
 */
public final class QueryFeedback {

  /** Characters of the feedback the LLM gets (each argument is already capped on its own). */
  static final int MAX_FOR_MODEL_CHARS = 500;

  private QueryFeedback() {}

  /** What the LLM reads to fix its SQL: one sentence per problem, without repeats. */
  public static String forModel(QueryException e) {
    Set<String> sentences = new LinkedHashSet<>();
    for (QueryProblem problem : e.problems()) {
      sentences.add(forModel(problem));
    }
    String text = String.join(" ", sentences);
    return text.length() <= MAX_FOR_MODEL_CHARS
        ? text
        : text.substring(0, MAX_FOR_MODEL_CHARS) + "…";
  }

  public static String forModel(QueryProblem p) {
    return switch (p.code()) {
      case EMPTY -> "A consulta está vazia.";
      case TOO_LONG -> "A consulta tem %s caracteres; o máximo é %s.".formatted(p.arg(0), p.arg(1));
      case NOT_SELECT ->
          "Só é permitida uma consulta SELECT (leitura). Comandos que alteram dados, configuração"
              + " ou arquivos não são aceitos.";
      case STATEMENT_COUNT -> "Envie exatamente uma consulta SELECT; vieram " + p.arg(0) + ".";
      case TOP_NODE -> "Só é permitida uma consulta SELECT (tipo " + p.arg(0) + ").";
      case TOO_DEEP ->
          "A consulta é aninhada demais (expressões ou subconsultas dentro de outras);"
              + " simplifique-a.";
      case SHOW ->
          "SHOW, DESCRIBE e SUMMARIZE não são permitidos; o schema já está no prompt. Escreva um"
              + " SELECT sobre as tabelas.";
      case FROM_KIND ->
          "Esse tipo de FROM (%s) não é permitido; use tabelas, subconsultas, joins ou unnest."
              .formatted(p.arg(0));
      case TABLE_FUNCTION ->
          "A função de tabela %s não é permitida; leia só as tabelas do schema (unnest pode)."
              .formatted(p.arg(0));
      case RECURSIVE_CTE -> "WITH RECURSIVE não é permitido; escreva a consulta sem recursão.";
      case NOT_MATERIALIZED_CTE ->
          "CTE com NOT MATERIALIZED não é permitida; use WITH nome AS (...) sem essa opção.";
      case TABLE -> "A tabela %s não existe ou não é permitida.".formatted(p.arg(0));
      case FUNCTION ->
          ("A função %s não está entre as funções permitidas (agregações, janelas, matemática,"
                  + " texto, datas e listas comuns).")
              .formatted(p.arg(0));
      case EXPRESSION ->
          ("A expressão %s não é permitida; use colunas, constantes, comparações, CASE, CAST,"
                  + " subconsultas e as funções permitidas.")
              .formatted(p.arg(0));
      case ALIAS_TOO_LONG ->
          "Nomes de coluna e apelidos têm no máximo %s caracteres; use um nome curto."
              .formatted(p.arg(0));
      case LITERAL_TOO_LONG ->
          ("Textos entre aspas têm no máximo %s caracteres; compare nomes com ILIKE e um trecho"
                  + " curto.")
              .formatted(p.arg(0));
      case LITERALS_TOO_LONG ->
          ("Os textos entre aspas da consulta somam mais de %s caracteres; a consulta deve ler os"
                  + " dados do banco, não escrever texto.")
              .formatted(p.arg(0));
      // DuckDB's own text, already filtered by format (DuckDbError).
      case DUCKDB -> p.arg(0);
      case QUALIFY_PLACEMENT ->
          "QUALIFY vem depois de GROUP BY e HAVING e antes de ORDER BY e LIMIT.";
      case DUCKDB_OPAQUE ->
          "O banco não conseguiu executar a consulta por um erro interno. Escreva a consulta de"
              + " outro jeito.";
      case MEMORY ->
          "A consulta usou memória demais e foi interrompida. Agregue ou filtre antes e não repita"
              + " textos ou listas grandes (string_agg, list) dentro de outras expressões.";
      case TIMEOUT -> "A consulta passou de %s s e foi interrompida.".formatted(p.arg(0));
      case WORKER_DIED ->
          "O processo de consultas parou, provavelmente por memória. Agregue ou filtre antes e não"
              + " repita textos ou listas grandes (string_agg, list) dentro de outras expressões.";
      case KILLED_BY_OTHER ->
          "Outra consulta passou do tempo ou da memória e o processo de consultas foi reiniciado;"
              + " tente de novo.";
      case NO_SLOT -> "Servidor ocupado.";
      case INTERRUPTED -> "Interrompido esperando a consulta.";
      case DATABASE_UNAVAILABLE -> "O banco de dados não está disponível.";
      case INTERNAL -> "Erro interno ao consultar os dados.";
    };
  }

  /** The note that tells the user and the LLM what a limit cut from the result. */
  public static String note(QueryResult.Truncation truncation) {
    return switch (truncation) {
      case ROWS -> "Mostrando só as primeiras linhas do resultado.";
      case CELL_TEXT -> "Algum texto longo foi cortado.";
      case LIST -> "Alguma lista longa foi cortada.";
      case RESPONSE_SIZE -> "O resultado era grande demais e foi cortado.";
    };
  }

  /** A generic sentence for the user: never the query, the database or DuckDB's text. */
  public static String forUser(QueryException e) {
    return switch (e) {
      case QueryRejectedException r -> AnalystException.Kind.NO_VALID_SQL.userMessage();
      case QueryFailedException f ->
          switch (f.kind()) {
            case ERROR -> "Não consegui consultar os dados para essa pergunta.";
            case TIMEOUT -> "A consulta demorou demais. Tente uma pergunta mais específica.";
            case MEMORY -> "A consulta exigiu memória demais. Tente uma pergunta mais específica.";
            case BUSY -> "Servidor ocupado, tente de novo em alguns segundos.";
            case UNAVAILABLE -> "Os dados não estão disponíveis no momento.";
          };
    };
  }
}
