package lab.fifo;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class FifoApplication {
    public static void main(String[] args) {
        SpringApplication.run(FifoApplication.class, args);
    }
}
