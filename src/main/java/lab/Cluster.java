package lab;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import io.grpc.*;
import com.google.protobuf.ByteString;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

@Component
public class Cluster {
    private final Map<String,ManagedChannel> nodes=new LinkedHashMap<>();
    private final JdbcTemplate db;
    private volatile List<String> live=List.of();
    private final AtomicLong repairs=new AtomicLong(), under=new AtomicLong();
    private volatile long scrubbed;
    private final Map<String,Set<String>> locations=new ConcurrentHashMap<>();

    public Cluster(JdbcTemplate db, MeterRegistry metrics) {
        this.db=db;
        for(String node:System.getenv().getOrDefault("NODES","node1,node2,node3,node4").split(","))
            nodes.put(node,ManagedChannelBuilder.forAddress(node,9090).usePlaintext().build());
        metrics.gauge("harbor.replicas.restored",repairs);
        metrics.gauge("harbor.blocks.degraded",under);
        metrics.gauge("harbor.nodes.live",this,c->c.live.size());
    }

    @PreDestroy void close(){ nodes.values().forEach(ManagedChannel::shutdownNow); }

    private <T> T call(String node,Function<ChunksGrpc.ChunksBlockingStub,T> fn,T fallback) {
        try {
            return fn.apply(ChunksGrpc.newBlockingStub(nodes.get(node)).withDeadlineAfter(1800,TimeUnit.MILLISECONDS));
        } catch (StatusRuntimeException e){ return fallback; }
    }

    @Scheduled(fixedDelay=1000)
    public void probe(){
        live=nodes.keySet().stream().filter(n->call(n,s->s.ping(Key.getDefaultInstance()).getOk(),false)).toList();
    }

    static Key key(String hash){return Key.newBuilder().setHash(hash).build();}

    private boolean valid(String node,String hash) {
        return call(node,s->s.verify(key(hash)).getOk(),false);
    }

    private boolean write(String node,String hash,byte[] data) {
        var block=Block.newBuilder().setHash(hash).setData(ByteString.copyFrom(data)).build();
        return call(node,s->s.write(block).getOk(),false);
    }

    byte[] read(String hash){
        // The inventory is a hint. During a membership change try every remaining node.
        var order=new LinkedHashSet<>(live);
        order.retainAll(locations.getOrDefault(hash,Set.of()));
        order.addAll(live);
        order.addAll(nodes.keySet());
        for(String node:order) {
            var block=call(node,s->s.read(key(hash)),null);
            if(block!=null) {
                byte[] bytes=block.getData().toByteArray();
                if(Ring.hash(bytes).equals(hash)) return bytes;
            }
        }
        throw unavailable("No healthy copy of "+hash);
    }

    static ResponseStatusException unavailable(String message) {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,message);
    }

    // Placement changes for a block must never race a second write or a scrub.
    synchronized void place(String hash,byte[] data){
        var owners=new Ring(live).owners(hash);
        if(owners.size()<2) throw unavailable("Two live nodes required");
        for(var n:owners)
            if(!valid(n,hash) && !write(n,hash,data)) throw unavailable("Retry this part");
        locations.put(hash,Set.copyOf(owners));
    }

    @Scheduled(fixedDelay=3000)
    public void scrub(){
        List<String> healthy=live;
        var ring=new Ring(healthy);
        long degraded=0;
        for(String hash:db.queryForList("select distinct hash from parts",String.class)) {
            if(!repair(hash,healthy,ring.owners(hash))) degraded++;
        }
        under.set(degraded);
        scrubbed=System.currentTimeMillis();
    }

    private synchronized boolean repair(String hash,List<String> healthy,List<String> owners){
        Set<String> good=new HashSet<>();
        for(String n:healthy) if(valid(n,hash)) good.add(n);
        if(!good.isEmpty()) {
            for(var n:owners) if(!good.contains(n)){
                try{
                    if(write(n,hash,read(hash)) && valid(n,hash)) {
                        good.add(n);
                        repairs.incrementAndGet();
                    }
                } catch (ResponseStatusException ignored) { /* retry on next pass */ }
            }
        }
        // Never evict an extra until two desired copies have passed verification.
        if(owners.size()==2 && good.containsAll(owners) && live.equals(healthy)){
            good.removeIf(n->!owners.contains(n) && call(n,s->s.drop(key(hash)).getOk(),false));
        }
        locations.put(hash,Set.copyOf(good));
        return good.size()>=2 && good.containsAll(owners);
    }

    Map<String,Object> status(){
        var counts=new TreeMap<String,Long>();
        nodes.keySet().forEach(n->counts.put(n,locations.values().stream().filter(s->s.contains(n)).count()));
        return Map.of("live",live,"copies",counts,"repaired",repairs.get(),"degraded",under.get(),
            "scrubbed",scrubbed,"blocks",locations.size());
    }
}
