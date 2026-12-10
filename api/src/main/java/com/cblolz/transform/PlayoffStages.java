package com.cblolz.transform;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Decides whether a game is a playoffs game. Leaguepedia's Tournaments.IsPlayoffs is per page, and
 * some pages hold the regular season and the playoffs together, told apart only by the tab of the
 * match (MatchSchedule.Tab). A playoffs page makes every game a playoffs game; on any other page, a
 * game is a playoffs game when its tab is one of the page's {@link TransformProperties.Stages}.
 * Pages that are not listed may only have "Week N" or "Day N" tabs: anything else stops the build,
 * so a new season never gets its playoffs silently marked as regular games.
 */
final class PlayoffStages {

  private static final Pattern REGULAR_TAB = Pattern.compile("(?i)(week|day) \\d+");

  private final Map<String, Set<String>> playoffTabs = new HashMap<>();
  private final Map<String, String> pageNames = new HashMap<>();
  private final Set<String> seenPages = new HashSet<>();
  private final Set<String> seenTabs = new HashSet<>();

  PlayoffStages(List<TransformProperties.Stages> stages) {
    for (TransformProperties.Stages stage : stages) {
      String page = lower(stage.tournament());
      Set<String> tabs =
          stage.playoffTabs().stream()
              .map(PlayoffStages::lower)
              .collect(Collectors.toCollection(TreeSet::new));
      if (playoffTabs.put(page, tabs) != null) {
        throw new IllegalStateException(
            "transform.stages lists '%s' twice".formatted(stage.tournament()));
      }
      pageNames.put(page, stage.tournament());
    }
  }

  /**
   * @param tournament the Tournaments row of the game
   * @param tab the MatchSchedule tab of the game's series, or null when there is none
   */
  boolean isPlayoffs(Map<String, String> tournament, String tab) {
    String page = tournament.get("OverviewPage");
    Set<String> declared = playoffTabs.get(lower(page));
    seenPages.add(lower(page));
    if ("1".equals(tournament.get("IsPlayoffs"))) {
      if (declared != null) {
        throw new IllegalStateException(
            "transform.stages lists '%s', but it is a playoffs page on Leaguepedia"
                .formatted(page));
      }
      return true;
    }
    if (tab == null) {
      throw new IllegalStateException(
          "No MatchSchedule tab for a game of '%s': cannot tell regular season from playoffs"
              .formatted(page));
    }
    if (declared == null) {
      if (!REGULAR_TAB.matcher(tab.strip()).matches()) {
        throw new IllegalStateException(
            ("'%s' has the tab '%s', which is not \"Week N\" or \"Day N\": list the page's playoff"
                    + " tabs in transform.stages (an empty list if it has no playoffs)")
                .formatted(page, tab));
      }
      return false;
    }
    seenTabs.add(lower(page) + "\n" + lower(tab));
    return declared.contains(lower(tab));
  }

  /** Fails when transform.stages names a page or a tab that no game used (likely a typo). */
  void checkAllUsed() {
    Set<String> unused = new TreeSet<>();
    playoffTabs.forEach((page, tabs) -> {
      if (!seenPages.contains(page)) {
        unused.add(pageNames.get(page));
      }
      for (String tab : tabs) {
        if (seenPages.contains(page) && !seenTabs.contains(page + "\n" + tab)) {
          unused.add(pageNames.get(page) + " / " + tab);
        }
      }
    });
    if (!unused.isEmpty()) {
      throw new IllegalStateException(
          "transform.stages names tournaments or tabs that are not in the data: " + unused);
    }
  }

  private static String lower(String value) {
    return value == null ? "" : value.strip().toLowerCase(Locale.ROOT);
  }
}
