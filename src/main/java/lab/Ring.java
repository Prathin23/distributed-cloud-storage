package lab;

import java.security.*;
import java.util.*;
import java.nio.charset.StandardCharsets;

final class Ring {
    private final NavigableMap<String,String> tokens = new TreeMap<>();
    Ring(Collection<String> nodes) {
        for (var node : nodes)
            for (int i=0;i<128;i++)
                tokens.put(hash((node+":"+i).getBytes(StandardCharsets.UTF_8)), node);
    }

    List<String> owners(String key) {
        var result = new LinkedHashSet<String>();
        for (var part : List.of(tokens.tailMap(key,true),tokens.headMap(key,false))) {
            for (var name : part.values()) {
                result.add(name);
                if (result.size()==2) return List.copyOf(result);
            }
        }
        return List.copyOf(result);
    }

    static String hash(byte[] data) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
