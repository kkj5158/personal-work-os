package com.kafka.backend.study.map;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static com.kafka.backend.study.map.StudyMapRepository.JSON;
import static com.kafka.backend.study.map.StudyMapService.check;

final class StudyMapSearch {
    private static final Pattern SPACES = Pattern.compile("(?U)\\s+");
    private static final int PATH_LIMIT = 8;

    private StudyMapSearch() {}

    static String query(String query, int limit) {
        String term = normalize(query);
        check(!term.isEmpty() && term.length() <= 120 && query.indexOf(0) < 0 && limit >= 1 && limit <= 20);
        return term;
    }

    static ObjectNode find(ObjectNode nodes, String term, int limit) {
        List<Match> matches = new ArrayList<>();
        int exactTitleCount = 0;
        for (JsonNode node : nodes) {
            if (node.path("archived").asBoolean()) continue;
            String title = normalize(node.path("title").asText());
            MatchKind kind;
            if (title.equals(term)) {
                exactTitleCount++;
                kind = MatchKind.EXACT_TITLE;
            } else if (title.contains(term)) {
                kind = MatchKind.PARTIAL_TITLE;
            } else if (normalize(node.path("summary").asText()).contains(term)) {
                kind = MatchKind.SUMMARY;
            } else {
                continue;
            }
            List<String> path = parentPath(nodes, node);
            matches.add(new Match(node, path, normalize(String.join("\0", path)), kind));
        }
        matches.sort(Comparator.comparing(Match::kind).thenComparing(Match::sortPath)
            .thenComparing(match -> match.node().path("id").asText()));
        ObjectNode result = JSON.createObjectNode()
            .put("exactTitleCount", exactTitleCount).put("truncated", matches.size() > limit);
        var candidates = result.putArray("items");
        for (Match match : matches.subList(0, Math.min(matches.size(), limit))) {
            JsonNode node = match.node();
            List<String> path = match.path();
            ObjectNode item = candidates.addObject()
                .put("id", node.path("id").asText())
                .put("title", node.path("title").asText())
                .put("version", node.path("version").asLong())
                .put("matchKind", match.kind().name())
                .put("pathTruncated", path.size() > PATH_LIMIT);
            var parentPath = item.putArray("parentPath");
            path.subList(Math.max(0, path.size() - PATH_LIMIT), path.size()).forEach(parentPath::add);
        }
        return result;
    }

    private static List<String> parentPath(ObjectNode nodes, JsonNode node) {
        List<String> path = new ArrayList<>();
        Set<String> visited = new HashSet<>();
        visited.add(node.path("id").asText());
        String parentId = node.path("parentId").asText(null);
        while (parentId != null && visited.add(parentId)) {
            JsonNode parent = nodes.path(parentId);
            if (parent.isMissingNode() || parent.path("archived").asBoolean()) break;
            path.add(parent.path("title").asText());
            parentId = parent.path("parentId").asText(null);
        }
        Collections.reverse(path);
        return path;
    }

    private static String normalize(String value) {
        return SPACES.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC)).replaceAll(" ")
            .trim().toLowerCase(Locale.ROOT);
    }

    private enum MatchKind { EXACT_TITLE, PARTIAL_TITLE, SUMMARY }

    private record Match(JsonNode node, List<String> path, String sortPath, MatchKind kind) {}
}
