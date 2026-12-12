package lab;

import java.util.*;
import java.time.Duration;
import java.io.IOException;
import jakarta.servlet.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ContentDisposition;
import org.springframework.dao.DataAccessException;
import static org.springframework.http.HttpStatus.*;

@RestController
@RequestMapping("/api")
public class ObjectsApi {
    static final int SIZE=1024*1024;
    final JdbcTemplate db;
    final Cluster cluster;
    final StringRedisTemplate redis;
    public ObjectsApi(JdbcTemplate db,Cluster cluster,StringRedisTemplate redis) {
        this.db=db;this.cluster=cluster;this.redis=redis;
    }

    public record Upload(String name,long bytes) {}
    @PostMapping("/uploads")
    public Map<String,Object> open(@RequestBody Upload file){
        if(file.name()==null || file.name().isBlank() || file.name().length()>180 ||
           file.name().matches("(?s).*[\\p{Cntrl}/].*") || file.bytes()<0 || file.bytes()>10L*1024*1024*1024)
            throw new ResponseStatusException(BAD_REQUEST,"Invalid name or size");
        UUID id=UUID.randomUUID();
        db.update("insert into uploads(id,name,bytes) values(?,?,?)",id,file.name(),file.bytes());
        return Map.of("id",id,"chunkSize",SIZE);
    }

    private Map<String,Object> file(UUID id) {
        var rows=db.queryForList("select * from uploads where id=?",id);
        if(rows.isEmpty()) throw new ResponseStatusException(NOT_FOUND);
        return rows.getFirst();
    }

    @GetMapping("/uploads/{id}")
    public Map<String,Object> status(@PathVariable UUID id) {
        var result=file(id);
        result.put("parts",db.queryForList("select idx,hash from parts where upload=? order by idx",id));
        return result;
    }

    @PutMapping("/uploads/{id}/{idx}")
    public synchronized Map<String,String> put(@PathVariable UUID id,@PathVariable int idx,HttpServletRequest req) throws IOException {
        var file=file(id);
        long expected=Math.min(SIZE,(long)file.get("bytes")-idx*(long)SIZE);
        if(idx<0 || expected<=0) throw new ResponseStatusException(BAD_REQUEST,"Index outside file");
        byte[] data=req.getInputStream().readNBytes(SIZE+1);
        if(data.length!=expected) throw new ResponseStatusException(BAD_REQUEST,"Incorrect part length");
        String hash=Ring.hash(data);
        var prior=db.queryForList("select hash from parts where upload=? and idx=?",String.class,id,idx);
        if(!prior.isEmpty() && !hash.equals(prior.getFirst()))
            throw new ResponseStatusException(CONFLICT,"Different bytes for the same part");
        if(prior.isEmpty()){
            if(file.get("version")!=null) throw new ResponseStatusException(CONFLICT);
            cluster.place(hash,data);
            db.update("insert into parts values(?,?,?,?)",id,idx,hash,data.length);
        }
        return Map.of("hash",hash);
    }

    @PostMapping("/uploads/{id}/complete")
    public synchronized Map<String,Object> finish(@PathVariable UUID id) {
        var row=file(id);
        if(row.get("version")==null) {
            long count=db.queryForObject("select count(*) from parts where upload=?",Long.class,id);
            if(count!=((long)row.get("bytes")+SIZE-1)/SIZE)
                throw new ResponseStatusException(CONFLICT,"Missing parts");
            db.update("update uploads set version=nextval('versions'),finished=now() where id=?",id);
        }
        return file(id);
    }

    // Version manifests never change after publication. A cache miss is always safe.
    private List<String> manifest(UUID id) {
        String key="manifest:"+id;
        try {
            var raw=redis.opsForValue().get(key);
            if(raw!=null) return List.of(raw.split(","));
        } catch(DataAccessException ignored){}
        var hashes=db.queryForList("select hash from parts where upload=? order by idx",String.class,id);
        if(!hashes.isEmpty()) try {
            redis.opsForValue().set(key,String.join(",",hashes),Duration.ofMinutes(15));
        } catch(DataAccessException ignored){}
        return hashes;
    }

    @GetMapping("/objects/{id}")
    public void download(@PathVariable UUID id,@RequestHeader(value="Range",required=false) String range,
                         HttpServletResponse response) throws IOException {
        var file=file(id);
        if(file.get("version")==null) throw new ResponseStatusException(NOT_FOUND);
        long size=(long)file.get("bytes"),start=0,end=size-1;
        response.setHeader("Accept-Ranges","bytes");
        if(range!=null) {
            try{
                if(!range.matches("bytes=[0-9]*-[0-9]*")) throw new NumberFormatException();
                String[] pair=range.substring(6).split("-",-1);
                if(pair[0].isEmpty()) start=Math.max(0,size-Long.parseLong(pair[1]));
                else {
                    start=Long.parseLong(pair[0]);
                    if(!pair[1].isEmpty()) end=Math.min(end,Long.parseLong(pair[1]));
                }
                if(start>end) throw new NumberFormatException();
            }catch(NumberFormatException error){
                response.setHeader("Content-Range","bytes */"+size);
                response.setStatus(416);return;
            }
            response.setStatus(206);
            response.setHeader("Content-Range","bytes "+start+"-"+end+"/"+size);
        }
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,ContentDisposition.attachment()
            .filename((String)file.get("name"),java.nio.charset.StandardCharsets.UTF_8).build().toString());
        response.setContentType("application/octet-stream");
        response.setContentLengthLong(end-start+1);
        var hashes=manifest(id);
        for(long pos=start;pos<=end;){
            byte[] block=cluster.read(hashes.get((int)(pos/SIZE)));
            int offset=(int)(pos%SIZE);
            int n=(int)Math.min(block.length-offset,end-pos+1);
            response.getOutputStream().write(block,offset,n);
            pos+=n;
        }
    }

    @GetMapping("/cluster")
    public Map<String,Object> overview(){
        var sizes=db.queryForMap("""
            select coalesce(sum(bytes),0) as logical,
            coalesce((select sum(bytes) from (select distinct p.hash,p.bytes from parts p
            join uploads u on p.upload=u.id where version is not null) t),0) as stored
            from uploads where version is not null
            """);
        return Map.of("cluster",cluster.status(),"sizes",sizes,"objects",
            db.queryForList("select * from uploads where version is not null order by version desc"));
    }
}
