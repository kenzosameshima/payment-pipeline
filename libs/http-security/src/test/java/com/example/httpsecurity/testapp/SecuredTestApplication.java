package com.example.httpsecurity.testapp;

import com.example.httpsecurity.AccessRules;
import com.example.httpsecurity.Caller;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** A service as the library sees one: a few endpoints, and access rules that forget one of them. */
@SpringBootApplication
public class SecuredTestApplication {

    @Bean
    AccessRules accessRules() {
        return new AccessRules()
                .allow(HttpMethod.GET, "/api/things", "things:read", "things:operate")
                .allow(HttpMethod.POST, "/api/things", "things:write")
                .allow(HttpMethod.GET, "/api/missing", "things:read");
    }

    @RestController
    static class ThingController {

        @GetMapping("/api/things")
        String read(Caller caller) {
            return caller.subject() + " operator=" + caller.has("things:operate");
        }

        @PostMapping("/api/things")
        String write(Caller caller) {
            return "written by " + caller.subject();
        }

        @GetMapping("/api/missing")
        String missing() {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        }

        @GetMapping("/api/forgotten")
        String forgotten() {
            return "nobody wrote a rule for this route";
        }
    }
}
