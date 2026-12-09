package com.findit.engine;

import com.findit.model.FileEntry;
import com.findit.persistence.IndexStore;
import com.findit.util.SearchQuery;
import com.findit.util.WildcardMatcher;
import javafx.application.Platform;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Parses raw query strings and executes searches against the disk-backed
 * {@link IndexStore}. Only candidate rows are streamed into RAM.
 */
public class SearchEngine {

    private static final Logger LOG = LoggerFactory.getLogger(SearchEngine.class);
    private static final String REGEX_PREFIX = "re:";

    private final IndexStore indexStore;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "findit-search");
        t.setDaemon(true);
        return t;
    });

    private Future<?> inFlight;

    private final AtomicLong generation = new AtomicLong(0);

    public SearchEngine(IndexStore indexStore) { this.indexStore = indexStore; }

    public void search(String rawQuery, boolean matchCase, boolean wholeWord,
                       boolean matchPath, boolean regexMode, int maxResults,
                       BiConsumer<List<FileEntry>, Long> onResult) {

        if (inFlight != null && !inFlight.isDone()) inFlight.cancel(true);
        final long myGen = generation.incrementAndGet();

        SearchQuery query = parseQuery(rawQuery, matchCase, wholeWord, matchPath, regexMode);

        inFlight = executor.submit(() -> {
            long startTime = System.currentTimeMillis();
            try {
                List<CompiledTerm> compiledExcludes = query.excludes().stream()
                        .map(t -> new CompiledTerm(t, query)).toList();
                List<List<CompiledTerm>> compiledOrGroups = query.orGroups().stream()
                        .map(g -> g.stream().map(t -> new CompiledTerm(t, query)).toList())
                        .toList();

                if (query.isEmpty()) {
                    if (generation.get() == myGen) {
                        long duration = System.currentTimeMillis() - startTime;
                        runSafe(() -> onResult.accept(List.of(), duration));
                    }
                    return;
                }

                List<FileEntry> results = new ArrayList<>(Math.min(1000, 64));
                final boolean[] previewSent = {false};

                // The trigram index covers names only, so it may narrow the scan
                // only when every term is matched against the name (not the path).
                String ftsTerm = query.matchPath() ? null : extractFtsTerm(query, regexMode);

                IndexStore.EntryVisitor visitor = (name, path, size, modified, isDir) -> {
                    if (Thread.currentThread().isInterrupted() || generation.get() != myGen) return false;
                    if (matches(name, path, size, isDir, query, compiledExcludes, compiledOrGroups)) {
                        FileEntry entry = new FileEntry(name, path, size, modified, isDir);
                        results.add(entry);
                        if (!previewSent[0] && results.size() == 20) {
                            final List<FileEntry> preview = new ArrayList<>(results);
                            if (generation.get() == myGen) {
                                long duration = System.currentTimeMillis() - startTime;
                                runSafe(() -> onResult.accept(preview, duration));
                            }
                            previewSent[0] = true;
                        }
                        if (results.size() >= maxResults) return false;
                    }
                    return true;
                };

                if (ftsTerm != null) {
                    indexStore.streamFts(ftsTerm, visitor);
                } else {
                    Prefilter prefilter = buildPrefilter(query, regexMode);
                    if (prefilter != null) indexStore.streamLike(prefilter.literal(), prefilter.onPath(), visitor);
                    else indexStore.streamAll(visitor);
                }

                if (generation.get() == myGen) {
                    final List<FileEntry> full = results;
                    long duration = System.currentTimeMillis() - startTime;
                    runSafe(() -> onResult.accept(full, duration));
                }

            } catch (Exception e) {
                if (generation.get() == myGen) LOG.warn("Search error: {}", e.getMessage());
            }
        });
    }

    private void runSafe(Runnable r) {
        try {
            Platform.runLater(r);
        } catch (IllegalStateException e) {
            r.run();
        }
    }

    /** A literal fragment every candidate row must contain, and the column to test. */
    private record Prefilter(String literal, boolean onPath) {}

    /**
     * Chooses a fragment SQLite can filter on instead of streaming every row
     * through JDBC. Only a single AND group qualifies: with OR groups no one
     * fragment is shared by all the alternatives, so narrowing would lose hits.
     */
    private Prefilter buildPrefilter(SearchQuery query, boolean regexMode) {
        if (regexMode || query.orGroups().size() != 1) return null;
        Prefilter best = null;
        for (String token : query.orGroups().get(0)) {
            String term = token.trim();
            if (term.isEmpty()) continue;
            String low = term.toLowerCase();
            if (low.startsWith(REGEX_PREFIX) || low.startsWith("ext:") || low.startsWith("size:")) continue;
            boolean onPath = query.matchPath();
            if (low.startsWith("path:")) {
                onPath = true;
                term = term.substring(5).trim();
            }
            String[] parts = (onPath && term.indexOf(',') >= 0) ? term.split(",") : new String[]{term};
            for (String part : parts) {
                String literal = longestLiteral(part.trim());
                if (literal == null) continue;
                // SQLite LIKE folds ASCII case only; a non-ASCII case-insensitive
                // term could match in Java but not in SQL, so leave that to a scan.
                if (!isAscii(literal) && !query.matchCase()) continue;
                if (best == null || literal.length() > best.literal().length())
                    best = new Prefilter(literal, onPath);
            }
        }
        return best;
    }

    /** Longest run of characters not covered by a wildcard (at least 2 chars). */
    private static String longestLiteral(String pattern) {
        String best = null;
        StringBuilder run = new StringBuilder();
        for (int i = 0; i <= pattern.length(); i++) {
            char c = i < pattern.length() ? pattern.charAt(i) : '*';
            if (c == '*' || c == '?') {
                if (run.length() >= 2 && (best == null || run.length() > best.length()))
                    best = run.toString();
                run.setLength(0);
            } else {
                run.append(c);
            }
        }
        return best;
    }

    private static boolean isAscii(String s) {
        for (int i = 0; i < s.length(); i++) if (s.charAt(i) >= 128) return false;
        return true;
    }

    private String extractFtsTerm(SearchQuery query, boolean regexMode) {
        if (regexMode) return null;
        if (query.orGroups().size() != 1) return null;
        for (List<String> group : query.orGroups()) {
            for (String tok : group) {
                String t = tok.trim();
                if (t.isEmpty()) continue;
                String low = t.toLowerCase();
                if (low.startsWith("re:") || low.startsWith("ext:") || low.startsWith("size:")
                        || low.startsWith("path:") || low.startsWith("!")) continue;
                if (t.contains("*") || t.contains("?")) continue;
                if (t.startsWith("\"") && t.endsWith("\"") && t.length() > 2)
                    t = t.substring(1, t.length() - 1);
                if (t.length() >= 3) return t;
            }
        }
        return null;
    }

    // ── Query Parsing ─────────────────────────────────────────────────────────

    public SearchQuery parseQuery(String raw, boolean matchCase, boolean wholeWord,
                                  boolean matchPath, boolean regexMode) {
        if (raw == null || raw.isBlank())
            return new SearchQuery(List.of(), List.of(), matchCase, wholeWord, matchPath, regexMode);

        List<String> tokens = tokenize(raw);

        List<List<String>> orGroups = new ArrayList<>();
        List<String> currentGroup = new ArrayList<>();
        for (String tok : tokens) {
            if ("|".equals(tok)) {
                if (!currentGroup.isEmpty()) { orGroups.add(new ArrayList<>(currentGroup)); currentGroup.clear(); }
            } else {
                currentGroup.add(tok);
            }
        }
        if (!currentGroup.isEmpty()) orGroups.add(currentGroup);

        List<String> excludes = new ArrayList<>();
        for (List<String> group : orGroups) {
            group.removeIf(t -> { if (t.startsWith("!")) { excludes.add(t.substring(1)); return true; } return false; });
        }
        orGroups.removeIf(List::isEmpty);

        return new SearchQuery(orGroups, excludes, matchCase, wholeWord, matchPath, regexMode);
    }

    private List<String> tokenize(String s) {
        List<String> tokens = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean inQuote = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"') { inQuote = !inQuote; }
            else if (c == '|' && !inQuote) {
                if (!cur.isEmpty()) { tokens.add(cur.toString()); cur = new StringBuilder(); }
                tokens.add("|");
            } else if (c == ' ' && !inQuote) {
                if (!cur.isEmpty()) { tokens.add(cur.toString()); cur = new StringBuilder(); }
            } else { cur.append(c); }
        }
        if (!cur.isEmpty()) tokens.add(cur.toString());
        return tokens;
    }

    // ── Search Execution ──────────────────────────────────────────────────────

    private boolean matches(String name, String path, long size, boolean isDir,
                            SearchQuery query,
                            List<CompiledTerm> excludes,
                            List<List<CompiledTerm>> orGroups) {
        boolean globalMatchPath = query.matchPath();

        for (CompiledTerm ex : excludes) {
            if (ex.matches(name, path, size, isDir, globalMatchPath)) return false;
        }
        if (orGroups.isEmpty()) return true;

        for (List<CompiledTerm> group : orGroups) {
            if (groupMatches(group, name, path, size, isDir, globalMatchPath)) return true;
        }
        return false;
    }

    private boolean groupMatches(List<CompiledTerm> terms, String name, String path, long size, boolean isDir, boolean globalMatchPath) {
        for (CompiledTerm term : terms) {
            if (!term.matches(name, path, size, isDir, globalMatchPath)) return false;
        }
        return true;
    }

    // ── CompiledTerm ──────────────────────────────────────────────────────────

    static class CompiledTerm {
        final Pattern pattern;
        final boolean isWildcard;
        final List<Pattern> multiWildcards;
        final boolean wholeWord;
        final boolean matchCase;
        final String raw;
        final String regexError;

        final boolean isSizeFilter;
        final long sizeThreshold;
        final boolean sizeGreater;
        final boolean forcePathMatch;
        final List<String> multiPaths;

        CompiledTerm(String originalRaw, SearchQuery context) {
            String workingRaw = originalRaw;
            this.wholeWord = context.wholeWord();
            this.matchCase = context.matchCase();

            boolean sizeF = false;
            long sThresh = 0;
            boolean sGreater = true;
            boolean fPath = false;
            List<String> mPaths = null;

            if (workingRaw.toLowerCase().startsWith("size:")) {
                sizeF = true;
                String s = workingRaw.substring(5).toLowerCase().trim();
                if (s.startsWith("<")) { sGreater = false; s = s.substring(1).trim(); }
                else if (s.startsWith(">")) { sGreater = true; s = s.substring(1).trim(); }
                long mult = 1;
                if (s.endsWith("gb") || s.endsWith("g")) { mult = 1024L*1024*1024; s = s.replaceAll("[a-z]", ""); }
                else if (s.endsWith("mb") || s.endsWith("m")) { mult = 1024L*1024; s = s.replaceAll("[a-z]", ""); }
                else if (s.endsWith("kb") || s.endsWith("k")) { mult = 1024L; s = s.replaceAll("[a-z]", ""); }
                else { s = s.replaceAll("[a-z]", ""); }
                try { sThresh = (long) (Double.parseDouble(s) * mult); } catch (Exception ignored) {}
            } else if (workingRaw.toLowerCase().startsWith("path:")) {
                fPath = true;
                workingRaw = workingRaw.substring(5);
                if (workingRaw.contains(",")) {
                    mPaths = new ArrayList<>();
                    for (String part : workingRaw.split(",")) {
                        String trimmed = part.trim();
                        if (!trimmed.isEmpty()) mPaths.add(trimmed);
                    }
                }
            }

            this.isSizeFilter = sizeF;
            this.sizeThreshold = sThresh;
            this.sizeGreater = sGreater;
            this.forcePathMatch = fPath;
            this.multiPaths = mPaths;
            this.raw = workingRaw;

            Pattern pc = null;
            boolean wildcard = false;
            List<Pattern> mWildcards = null;
            String err = null;

            if (!isSizeFilter) {
                if (workingRaw.startsWith(REGEX_PREFIX) || context.regexMode()) {
                    String p = workingRaw.startsWith(REGEX_PREFIX) ? workingRaw.substring(REGEX_PREFIX.length()) : workingRaw;
                    int flags = context.matchCase() ? 0 : Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;
                    try { pc = Pattern.compile(p, flags); }
                    catch (PatternSyntaxException e) { err = e.getDescription(); }
                } else if (workingRaw.toLowerCase().startsWith("ext:")) {
                    String extStr = workingRaw.substring(4);
                    if (extStr.contains(",")) {
                        mWildcards = new ArrayList<>();
                        for (String ext : extStr.split(",")) {
                            ext = ext.trim();
                            if (!ext.isEmpty()) {
                                mWildcards.add(WildcardMatcher.toPattern("*." + (ext.startsWith(".") ? ext.substring(1) : ext), context.matchCase()));
                            }
                        }
                    } else {
                        String ext = extStr.trim();
                        pc = WildcardMatcher.toPattern("*." + (ext.startsWith(".") ? ext.substring(1) : ext), context.matchCase());
                        wildcard = true;
                    }
                } else if (WildcardMatcher.isWildcard(workingRaw)) {
                    pc = WildcardMatcher.toPattern(workingRaw, context.matchCase());
                    wildcard = true;
                }
            }

            this.pattern = pc;
            this.isWildcard = wildcard;
            this.multiWildcards = mWildcards;
            this.regexError = err;
        }

        boolean matches(String name, String path, long size, boolean isDir, boolean globalMatchPath) {
            if (isSizeFilter) {
                if (isDir) return false;
                return sizeGreater ? size >= sizeThreshold : size <= sizeThreshold;
            }

            String target = (globalMatchPath || forcePathMatch) ? path : name;

            if (forcePathMatch && multiPaths != null) {
                for (String p : multiPaths) {
                    boolean pMatches = matchCase ? (wholeWord ? containsWholeWordExact(target, p) : target.contains(p))
                                                 : (wholeWord ? containsWholeWordIgnoreCase(target, p) : containsIgnoreCase(target, p));
                    if (pMatches) return true;
                }
                return false;
            }

            if (multiWildcards != null) {
                for (Pattern p : multiWildcards) {
                    if (p.matcher(target).matches()) return true;
                }
                return false;
            }

            if (pattern != null) {
                return isWildcard ? pattern.matcher(target).matches() : pattern.matcher(target).find();
            }
            if (matchCase) {
                return wholeWord ? containsWholeWordExact(target, raw) : target.contains(raw);
            } else {
                return wholeWord ? containsWholeWordIgnoreCase(target, raw) : containsIgnoreCase(target, raw);
            }
        }

        private static boolean containsIgnoreCase(String target, String term) {
            final int limit = target.length() - term.length();
            final int termLen = term.length();
            for (int i = 0; i <= limit; i++) {
                if (target.regionMatches(true, i, term, 0, termLen)) return true;
            }
            return false;
        }

        private static boolean containsWholeWordIgnoreCase(String target, String term) {
            final int limit = target.length() - term.length();
            final int termLen = term.length();
            for (int i = 0; i <= limit; i++) {
                if (target.regionMatches(true, i, term, 0, termLen)) {
                    boolean beforeOk = i == 0 || !Character.isLetterOrDigit(target.charAt(i - 1));
                    boolean afterOk  = i + termLen >= target.length() || !Character.isLetterOrDigit(target.charAt(i + termLen));
                    if (beforeOk && afterOk) return true;
                }
            }
            return false;
        }

        private static boolean containsWholeWordExact(String target, String term) {
            final int termLen = term.length();
            int idx = target.indexOf(term);
            while (idx >= 0) {
                boolean beforeOk = idx == 0 || !Character.isLetterOrDigit(target.charAt(idx - 1));
                boolean afterOk  = idx + termLen >= target.length() || !Character.isLetterOrDigit(target.charAt(idx + termLen));
                if (beforeOk && afterOk) return true;
                idx = target.indexOf(term, idx + 1);
            }
            return false;
        }
    }
}