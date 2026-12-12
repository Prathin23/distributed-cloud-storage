package lab;

import io.grpc.ServerBuilder;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class Harbor {
    public static void main(String[] args) throws Exception {
        if ("node".equals(System.getenv("ROLE"))) {
            var server = ServerBuilder.forPort(9090).addService(new Disk()).build().start();
            Runtime.getRuntime().addShutdownHook(new Thread(server::shutdown));
            server.awaitTermination();
        } else SpringApplication.run(Harbor.class,args);
    }
}
