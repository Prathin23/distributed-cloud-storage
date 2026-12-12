package lab;

import java.nio.file.*;
import java.io.IOException;
import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;

final class Disk extends ChunksGrpc.ChunksImplBase {
    private static Path path(String hash) {
        if (!hash.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("hash");
        return Path.of("/data",hash);
    }

    private static void ack(StreamObserver<Ack> out,boolean ok) {
        out.onNext(Ack.newBuilder().setOk(ok).build());
        out.onCompleted();
    }

    public void ping(Key key,StreamObserver<Ack> out) { ack(out,true); }

    public void write(Block block,StreamObserver<Ack> out) {
        var data=block.getData().toByteArray();
        if (!Ring.hash(data).equals(block.getHash())) { ack(out,false); return; }
        try {
            var dest=path(block.getHash());
            var tmp=Files.createTempFile(dest.getParent(),"write-",".tmp");
            try {
                Files.write(tmp,data);
                Files.move(tmp,dest,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
            } finally { Files.deleteIfExists(tmp); }
            ack(out,true);
        } catch(IOException e){ out.onError(Status.INTERNAL.withCause(e).asRuntimeException()); }
    }

    private static byte[] checked(Key key) throws IOException {
        byte[] data=Files.readAllBytes(path(key.getHash()));
        if(!Ring.hash(data).equals(key.getHash())) throw new IOException("corrupt block");
        return data;
    }

    public void read(Key key, StreamObserver<Block> out) {
        try {
            out.onNext(Block.newBuilder().setHash(key.getHash()).setData(ByteString.copyFrom(checked(key))).build());
            out.onCompleted();
        } catch(IOException e){ out.onError(Status.DATA_LOSS.asRuntimeException()); }
    }

    public void verify(Key key, StreamObserver<Ack> out) {
        try { checked(key); ack(out,true); } catch(IOException e){ ack(out,false); }
    }

    public void drop(Key key, StreamObserver<Ack> out) {
        try { Files.deleteIfExists(path(key.getHash())); ack(out,true); }
        catch(IOException e){ ack(out,false); }
    }
}
