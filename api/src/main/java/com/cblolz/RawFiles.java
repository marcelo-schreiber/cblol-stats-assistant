package com.cblolz;

/**
 * Names in {@code raw/} that both sides agree on: the ingest writes them, the transform reads them.
 * Shared here so neither package depends on the other.
 */
public final class RawFiles {

  private RawFiles() {}

  /**
   * The file name of a game's Riot JSON and timeline: "V5 data:LOLTMNT01 191597" becomes
   * "LOLTMNT01_191597".
   */
  public static String gameId(String statsPage) {
    String name = statsPage.substring(statsPage.indexOf(':') + 1).strip();
    return name.replaceAll("[^A-Za-z0-9._-]+", "_");
  }
}
