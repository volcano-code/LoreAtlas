package com.loreatlas.catalog;

import static com.loreatlas.catalog.GlossaryService.*;
import java.util.*;

/** One trie per bounded lookup. Filter scope before choosing the longest span. */
final class GlossaryMatcher {
    private static final class Node {
        final Map<Character,Node> children=new HashMap<>();
        final Map<String,String> candidates=new TreeMap<>();
        int priority;
    }
    private final Node root=new Node();

    GlossaryMatcher(Snapshot snapshot,String work,String universe) {
        for (Term term:snapshot.terms()) {
            if (term.universe()!=null && !term.universe().equals(universe)) continue;
            if (term.workId()!=null && !term.workId().equals(work)) continue;
            int priority=snapshot.preferredIds().contains(term.id()) ? 4 :
                    term.workId()!=null ? 3 : term.universe()!=null ? 2 : 1;
            add(term.original(),term,priority);
            for (String alias:term.aliases()) add(alias,term,priority);
        }
    }

    private void add(String name,Term term,int priority) {
        Node node=root;
        for (int i=0;i<name.length();i++)
            node=node.children.computeIfAbsent(Character.toLowerCase(name.charAt(i)),c->new Node());
        if (priority<node.priority) return;
        if (priority>node.priority) node.candidates.clear();
        node.priority=priority;
        node.candidates.put(term.id(),term.translation());
    }

    private static boolean word(char c) {
        return Character.UnicodeScript.of(c)==Character.UnicodeScript.LATIN || Character.isDigit(c) || c=='_';
    }

    private static boolean boundary(String text,int pos) {
        return pos==0 || pos==text.length() || !word(text.charAt(pos-1)) || !word(text.charAt(pos));
    }

    void scan(SourceId source,String text,List<TermMatch> matches) {
        for (int start=0;start<text.length();) {
            if (!boundary(text,start)) { start++; continue; }
            Node node=root, best=null;
            int end=start;
            for (int i=start;i<text.length();i++) {
                node=node.children.get(Character.toLowerCase(text.charAt(i)));
                if (node==null) break;
                if (!node.candidates.isEmpty() && boundary(text,i+1)) { best=node; end=i+1; }
            }
            if (best==null) { start++; continue; }
            if (matches.size()>=256 || best.candidates.size()>32)
                throw new ApiException(413,"TERM_MATCH_LIMIT","Reduce the selection or disambiguate the glossary");
            var translations=new HashSet<>(best.candidates.values());
            boolean conflict=translations.size()>1;
            matches.add(new TermMatch(source,start,end,conflict?"review_required":"matched",
                    conflict ? null : translations.iterator().next(),List.copyOf(best.candidates.keySet())));
            start=end;
        }
    }
}
