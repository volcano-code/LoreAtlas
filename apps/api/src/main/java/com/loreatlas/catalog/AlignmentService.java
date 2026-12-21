package com.loreatlas.catalog;

import static com.loreatlas.catalog.EditorialStore.*;
import java.util.*;
import java.util.stream.IntStream;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class AlignmentService {
    public record Input(Long expectedVersion,List<Integer> sourceIds,List<Integer> targetIds,Boolean reset) {}
    public record Result(String alignmentId,long version) {}
    public record Mapping(long version,List<Integer> sourceIds,List<Integer> targetIds) {}
    private final EditorialStore store;
    public AlignmentService(EditorialStore store) { this.store=store; }

    private static void consecutive(List<Integer> values,boolean allowEmpty) {
        valid(values!=null && (allowEmpty || !values.isEmpty()) && values.size()<=32);
        int previous=-1;
        for (var n:values) {
            valid(n!=null && n>=0 && (previous<0 || n-previous==1));
            previous=n;
        }
    }
    private static List<Integer> ids(int a,int b) {
        return IntStream.rangeClosed(a,b).boxed().toList();
    }

    long version(String id) {
        return store.db.queryForObject("SELECT COALESCE(MAX(version),0) FROM translation_alignments WHERE job_id=?",
                Long.class,id);
    }

    public Mapping locate(String id,int ordinal,boolean available) {
        long version=version(id);
        var singles=List.of(ordinal);
        if (version==0 || !available) return new Mapping(version,singles,available?singles:List.of());
        var mappings=store.db.query("""
                SELECT first_source,last_source,first_target,last_target FROM translation_alignments
                WHERE job_id=? AND active=TRUE AND first_affected<=? AND last_affected>=?
                """,(rs,n)->{
            int a=rs.getInt(1), b=rs.getInt(2);
            if (ordinal<a || ordinal>b) return new Mapping(version,singles,List.of());
            return new Mapping(version,ids(a,b),rs.getObject(3)==null?List.of():ids(rs.getInt(3),rs.getInt(4)));
        },id,ordinal,ordinal);
        return mappings.isEmpty()?new Mapping(version,singles,singles):mappings.getFirst();
    }

    // Caller holds the job lock so this index agrees with all pages of an export.
    Map<Integer,Mapping> active(String id) {
        var index=new HashMap<Integer,Mapping>();
        long version=version(id);
        store.db.query("""
                SELECT first_source,last_source,first_target,last_target,first_affected,last_affected
                FROM translation_alignments WHERE job_id=? AND active=TRUE
                """,rs->{
            var src=ids(rs.getInt(1),rs.getInt(2));
            var dst=rs.getObject(3)==null?List.<Integer>of():ids(rs.getInt(3),rs.getInt(4));
            for (int n=rs.getInt(5);n<=rs.getInt(6);n++)
                index.put(n,src.contains(n)?new Mapping(version,src,dst):new Mapping(version,List.of(n),List.of()));
        },id);
        return index;
    }

    @Transactional
    public Result save(String actor,String id,Input input) {
        var job=store.authorize(actor,id,false,true);
        valid(input!=null && input.expectedVersion!=null && input.expectedVersion>=0);
        consecutive(input.sourceIds,false);
        consecutive(input.targetIds,true);
        require(input.expectedVersion==version(id));
        int first=input.sourceIds.getFirst(), last=input.sourceIds.getLast();
        Integer a=input.targetIds.isEmpty()?null:input.targetIds.getFirst();
        Integer b=input.targetIds.isEmpty()?null:input.targetIds.getLast();
        boolean reset=Boolean.TRUE.equals(input.reset);
        int from=a==null?first:Math.min(first,a), to=b==null?last:Math.max(last,b);
        valid(to-from<32);
        var segments=store.range(job,from,to);
        valid(segments.size()==to-from+1 && segments.stream().map(Segment::chapter).distinct().count()==1);
        require(segments.stream().allMatch(s->s.source()!=null && s.machine()!=null && !s.state().locked()));

        // Replacing part of an existing group resets its remaining members to their original anchors.
        var prior=store.db.query("""
                SELECT first_affected,last_affected FROM translation_alignments WHERE job_id=? AND active=TRUE
                AND first_affected<=? AND last_affected>=?
                """,(rs,n)->new int[]{rs.getInt(1),rs.getInt(2)},id,to,from);
        for (var span:prior)
            require(store.range(job,span[0],span[1]).stream().noneMatch(s->s.state().locked()));
        store.db.update("""
                UPDATE translation_alignments SET active=FALSE WHERE job_id=? AND active=TRUE
                AND first_affected<=? AND last_affected>=?
                """,id,to,from);
        long next=input.expectedVersion+1;
        String key=UUID.randomUUID().toString();
        store.db.update("""
                INSERT INTO translation_alignments(job_id,version,alignment_id,first_source,last_source,first_target,
                        last_target,first_affected,last_affected,active,is_reset) VALUES(?,?,?,?,?,?,?,?,?,?,?)
                """,id,next,key,first,last,a,b,from,to,!reset,reset);
        store.access.require(actor,id,false);
        return new Result(key,next);
    }
}
