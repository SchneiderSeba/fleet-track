package ie.fleettrack;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class FleetTrack {
    public static void main(String[] args) {
        SpringApplication.run(FleetTrack.class, args);
    }
}
