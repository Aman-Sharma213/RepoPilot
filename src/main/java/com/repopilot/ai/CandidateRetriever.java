package com.repopilot.ai;

import com.repopilot.symbol.Symbol;
import com.repopilot.symbol.SymbolIndex;
import com.repopilot.symbol.SymbolKind;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Deterministic candidate retrieval: finds symbols whose names, owners and annotations overlap the
 * words of the request.
 *
 * <p>This runs before any AI call. The model only ever ranks symbols that really exist, which makes
 * hallucinated targets impossible to introduce, and it gives the tool a full fallback path when
 * Groq is unavailable.
 */
public class CandidateRetriever {

    private static final Set<String> STOP_WORDS = Set.of("the", "a", "an", "to", "for", "of", "in", "on", "and",
            "or", "with", "into", "from", "change", "changes", "refactor", "refactoring", "update", "updating",
            "modify", "fix", "add", "adding", "remove", "support", "accept", "make", "new", "use", "using");

    private final SymbolIndex index;

    public CandidateRetriever(SymbolIndex index) {
        this.index = index;
    }

    public List<TargetCandidate> retrieve(String description, int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<String> queryTokens = tokenize(description);
        queryTokens = distinct(queryTokens);
        Map<String, Integer> documentFrequency = documentFrequency();
        List<TargetCandidate> candidates = new ArrayList<>();
        for (Symbol symbol : index.all()) {
            if (symbol.kind() == SymbolKind.PARAMETER) {
                continue;
            }
            double score = score(symbol, queryTokens, documentFrequency);
            if (score <= 0) {
                continue;
            }
            candidates.add(new TargetCandidate(symbol.id(), symbol.kind().name(), symbol.file(),
                    symbol.location().startLine(), round(score), signature(symbol)));
        }
        candidates.sort(Comparator.comparingDouble(TargetCandidate::score).reversed()
                .thenComparing(c -> c.symbol().value()));
        return candidates.stream().limit(limit).toList();
    }

    private double score(Symbol symbol, List<String> queryTokens, Map<String, Integer> documentFrequency) {
        if (queryTokens.isEmpty()) {
            return 0;
        }
        Set<String> nameTokens = new LinkedHashSet<>(tokenize(symbol.simpleName()));
        Set<String> ownerTokens = new LinkedHashSet<>(tokenize(symbol.ownerFqn()));
        Set<String> supportingTokens = new LinkedHashSet<>();
        symbol.annotations().forEach(a -> supportingTokens.addAll(tokenize(a)));
        if (symbol.type() != null) {
            supportingTokens.addAll(tokenize(symbol.type()));
        }
        symbol.parameterTypes().forEach(p -> supportingTokens.addAll(tokenize(p)));

        double matchedWeight = 0;
        double totalWeight = 0;
        for (String token : queryTokens) {
            double idf = 1.0 + Math.log1p((double) index.size()
                    / (1.0 + documentFrequency.getOrDefault(token, 0)));
            totalWeight += idf;

            double weight = matchWeight(token, nameTokens);
            if (weight > 0) {
                weight *= 3.0;
            } else {
                weight = matchWeight(token, ownerTokens);
                if (weight > 0) {
                    weight *= 1.5;
                } else {
                    weight = matchWeight(token, supportingTokens);
                }
            }
            if (weight > 0) {
                matchedWeight += weight * idf;
            }
        }
        if (matchedWeight == 0) {
            return 0;
        }
        double coverage = matchedWeight / (totalWeight * 3.0);
        double kindWeight = switch (symbol.kind()) {
            case METHOD -> 1.0;
            case CONSTRUCTOR -> 0.85;
            case CLASS, INTERFACE, RECORD, ENUM -> 0.8;
            case FIELD -> 0.55;
            default -> 0.45;
        };
        double exactName = normalizeIdentifier(symbol.simpleName()).equals(
                normalizeIdentifier(String.join("", queryTokens))) ? 0.15 : 0;
        double nameBonus = nameTokens.stream().anyMatch(queryTokens::contains) ? 0.2 : exactName;
        return Math.min(1.0, coverage * kindWeight + nameBonus + exactName);
    }

    private double matchWeight(String query, Set<String> symbolTokens) {
        for (String token : symbolTokens) {
            if (token.equals(query)) {
                return 1.0;
            }
            String queryStem = stem(query);
            String tokenStem = stem(token);
            if (!queryStem.isEmpty() && queryStem.equals(tokenStem)) {
                return 0.85;
            }
            if (token.length() > 3 && query.length() > 3
                    && (token.startsWith(query) || query.startsWith(token))) {
                return 0.55;
            }
        }
        return 0;
    }

    private Map<String, Integer> documentFrequency() {
        Map<String, Integer> frequency = new HashMap<>();
        for (Symbol symbol : index.all()) {
            Set<String> tokens = new LinkedHashSet<>(tokenize(symbol.simpleName()));
            tokens.addAll(tokenize(symbol.ownerFqn()));
            symbol.annotations().forEach(a -> tokens.addAll(tokenize(a)));
            if (symbol.type() != null) {
                tokens.addAll(tokenize(symbol.type()));
            }
            symbol.parameterTypes().forEach(p -> tokens.addAll(tokenize(p)));
            for (String token : tokens) {
                frequency.merge(token, 1, Integer::sum);
            }
        }
        return frequency;
    }

    private static List<String> distinct(List<String> tokens) {
        return tokens.stream().distinct().toList();
    }

    private static String normalizeIdentifier(String text) {
        return String.join("", tokenize(text));
    }

    private static String stem(String word) {
        if (word.startsWith("validat")) {
            return "validat";
        }
        if (word.startsWith("commit")) {
            return "commit";
        }
        if (word.length() > 4 && word.endsWith("ies")) {
            return word.substring(0, word.length() - 3) + "y";
        }
        if (word.length() > 5 && word.endsWith("ing")) {
            String stem = word.substring(0, word.length() - 3);
            if (stem.endsWith(stem.substring(0, 1))) {
                stem = stem.substring(0, stem.length() - 1);
            }
            return stem;
        }
        if (word.length() > 4 && word.endsWith("ed")) {
            return word.substring(0, word.length() - 2);
        }
        if (word.length() > 4 && word.endsWith("s") && !word.endsWith("ss")) {
            return word.substring(0, word.length() - 1);
        }
        if (word.length() > 7 && word.endsWith("tion")) {
            return word.substring(0, word.length() - 4);
        }
        return word;
    }

    private String signature(Symbol symbol) {
        if (symbol.kind().isCallable()) {
            return symbol.type() + " " + symbol.simpleName() + "(" + String.join(", ", symbol.parameterTypes())
                    + ")";
        }
        return symbol.kind().name().toLowerCase(Locale.ROOT) + " " + symbol.simpleName();
    }

    /** Splits identifiers and prose into lowercase words: {@code AuthTokenValidator} -&gt; auth, token, validator. */
    public static List<String> tokenize(String text) {
        if (text == null || text.isBlank()) {
            return List.of();
        }
        List<String> tokens = new ArrayList<>();
        for (String part : text.split("[^A-Za-z0-9]+")) {
            if (part.isBlank()) {
                continue;
            }
            for (String word : part.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) {
                String lower = word.toLowerCase(Locale.ROOT);
                if (lower.length() > 1 && !STOP_WORDS.contains(lower)) {
                    tokens.add(lower);
                }
            }
        }
        return tokens;
    }

    private static double round(double value) {
        return Math.round(value * 100d) / 100d;
    }
}
