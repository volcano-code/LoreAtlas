package com.loreatlas.catalog;

import static com.loreatlas.catalog.Models.*;
import java.net.URI;
import java.time.LocalDate;
import java.util.*;
import java.util.function.Function;
import org.springframework.stereotype.Component;

@Component
public class DatasetValidator {
    public static final Set<String> CATEGORIES = Set.of("fantasy", "aos", "30k", "40k");
    public void validate(Dataset d) {
        require(d != null && d.schemaVersion() == 1, "schemaVersion must be 1");
        text(d.datasetVersion(), "datasetVersion", 100);
        var sources = unique(d.sources(), Source::id, "sources", 2000);
        var entities = unique(d.entities(), Entity::id, "entities", 2000);
        var works = unique(d.works(), Work::id, "works", 500);
        require(!sources.isEmpty() && !works.isEmpty(), "An import needs sources and works");
        for (Source s : sources.values()) {
            text(s.title(), "source.title", 500); https(s.url(), "source.url");
            enumValue(s.sourceType(), Set.of("publisher", "official", "authorized_retailer"), "sourceType");
            try { LocalDate.parse(s.checkedAt()); } catch (Exception e) { throw ApiException.invalid("checkedAt must be an ISO date"); }
            require(s.permissions() != null && s.permissions().metadata() && !s.permissions().embedding()
                    && !s.permissions().llmContext() && !s.permissions().fullText(), "M1 accepts metadata-only source permissions");
            optionalText(s.notes(), "source.notes", 2000);
        }
        for (Entity e : entities.values()) {
            text(e.name(), "entity.name", 200); text(e.englishName(), "entity.englishName", 200);
            enumValue(e.type(), Set.of("character", "faction"), "entity.type");
            strings(e.aliases(), "entity.aliases", 50, 200);
            strings(e.categories(), "entity.categories", 4, 16);
            require(!e.categories().isEmpty() && CATEGORIES.containsAll(e.categories()), "Invalid entity categories");
        }
        var editionIds = new HashSet<String>();
        for (Work w : works.values()) {
            text(w.title(), "work.title", 300); text(w.author(), "work.author", 300);
            optionalText(w.chineseTitle(), "work.chineseTitle", 300);
            optionalText(w.series(), "work.series", 300);
            enumValue(w.category(), CATEGORIES, "work.category");
            enumValue(w.kind(), Set.of("novel", "novella", "anthology", "omnibus"), "work.kind");
            enumValue(w.chineseTitleStatus(), Set.of("official", "working", "none"), "chineseTitleStatus");
            require("none".equals(w.chineseTitleStatus()) ? w.chineseTitle() == null : w.chineseTitle() != null && !w.chineseTitle().isBlank(), "Chinese title must match its status");
            require(w.sequence() == null || Double.isFinite(w.sequence()) && w.sequence() >= 0, "Invalid sequence");
            require(w.year() == null || w.year() >= 1900 && w.year() <= 2100, "Invalid publication year");
            text(w.intro(), "work.intro", 1200);
            require("bibliographic".equals(w.introStatus()), "Only bibliographic introductions are accepted");
            require(!w.siteReadable(), "M1 does not host novel text");
            strings(w.aliases(), "work.aliases", 50, 300);
            refs(w.sourceIds(), sources.keySet(), "work.sourceIds");
            require(w.entities() != null && w.entities().size() <= 50, "Invalid work.entities");
            var related = new HashSet<String>();
            for (Relation r : w.entities()) {
                require(r != null && entities.containsKey(r.entityId()), "Unknown entity reference");
                require(related.add(r.entityId()), "Duplicate relation");
                require(entities.get(r.entityId()).categories().contains(w.category()), "Entity category does not match work");
                enumValue(r.role(), Set.of("protagonist", "major_support", "setting"), "relation.role");
                require("source_checked".equals(r.reviewStatus()), "Invalid relation.reviewStatus");
                refs(r.evidenceIds(), new HashSet<>(w.sourceIds()), "relation.evidenceIds");
            }
            require(w.editions() != null && w.editions().size() <= 30, "Invalid editions");
            boolean verifiedChinese = false;
            for (Edition ed : w.editions()) {
                require(ed != null, "Null edition"); id(ed.id(), "edition.id");
                require(editionIds.add(ed.id()), "Duplicate edition ID");
                text(ed.title(), "edition.title", 500);
                enumValue(ed.language(), Set.of("en", "zh-CN"), "edition.language");
                enumValue(ed.verification(), Set.of("verified", "unverified"), "edition.verification");
                enumValue(ed.access(), Set.of("external", "unavailable"), "edition.access");
                optionalText(ed.publisher(), "edition.publisher", 300); optionalText(ed.translator(), "edition.translator", 300);
                optionalText(ed.isbn(), "edition.isbn", 30);
                if (ed.url() != null) https(ed.url(), "edition.url");
                require(!"external".equals(ed.access()) || ed.url() != null, "External edition requires a URL");
                refs(ed.sourceIds(), new HashSet<>(w.sourceIds()), "edition.sourceIds");
                verifiedChinese |= "zh-CN".equals(ed.language()) && "verified".equals(ed.verification());
            }
            require(w.verifiedChinese() == verifiedChinese, "verifiedChinese must derive from verified Chinese editions");
            require(!"official".equals(w.chineseTitleStatus()) || verifiedChinese, "Official Chinese title needs a verified edition");
        }
    }
    private <T> Map<String,T> unique(List<T> values, Function<T,String> key, String field, int max) {
        require(values != null && values.size() <= max, "Invalid " + field);
        var out = new LinkedHashMap<String,T>();
        for (T v : values) {
            require(v != null, "Null " + field + " item"); String k = key.apply(v); id(k, field + ".id");
            require(out.putIfAbsent(k, v) == null, "Duplicate " + field + " ID");
        }
        return out;
    }
    private void refs(List<String> refs, Set<String> allowed, String field) {
        strings(refs, field, 100, 120);
        require(!refs.isEmpty() && allowed.containsAll(refs), "Missing or unknown " + field);
    }
    private void strings(List<String> values, String field, int max, int length) {
        require(values != null && values.size() <= max, "Invalid " + field);
        var unique = new HashSet<String>();
        for (String v : values) { text(v, field, length); require(unique.add(v), "Duplicate " + field); }
    }
    private void enumValue(String value, Set<String> allowed, String field) { require(value != null && allowed.contains(value), "Invalid " + field); }
    private void id(String value, String field) { require(value != null && value.matches("[a-z0-9][a-z0-9-]{0,119}"), "Invalid " + field); }
    private void text(String value, String field, int max) { require(value != null && !value.isBlank() && value.length() <= max, "Invalid " + field); }
    private void optionalText(String value, String field, int max) { require(value == null || value.length() <= max, "Invalid " + field); }
    private void https(String value, String field) {
        try {
            URI uri = URI.create(value);
            require(value.length() <= 2048 && "https".equals(uri.getScheme()) && uri.getHost() != null
                    && uri.getUserInfo() == null && (uri.getPort() == -1 || uri.getPort() == 443), "Invalid " + field);
        } catch (IllegalArgumentException | NullPointerException e) { throw ApiException.invalid("Invalid " + field); }
    }
    private static void require(boolean condition, String message) { if (!condition) throw ApiException.invalid(message); }
}
