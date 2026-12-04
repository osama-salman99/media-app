package work.osmosis.mediaapp;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * A private media library at media.example.test: originals in, originals out, nothing recompressed.
 *
 * <p>It began life as {@code home.example.test/photos}, a photo drop, and was
 * split out here because it is somewhere to keep files that messaging
 * apps would otherwise destroy.
 *
 * <p>Every path is behind the shared SSO wall, which arrives via auth-core's auto-configuration
 * (default-deny; see {@code application.yml}). This app never checks a password itself.
 */
@SpringBootApplication
@EnableScheduling
public class MediaAppApplication {
    public static void main(String[] args) {
        SpringApplication.run(MediaAppApplication.class, args);
    }
}
