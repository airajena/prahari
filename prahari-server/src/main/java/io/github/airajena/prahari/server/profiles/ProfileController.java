package io.github.airajena.prahari.server.profiles;

import io.github.airajena.prahari.server.web.AuditLog;
import io.github.airajena.prahari.server.web.Caller;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** The profile endpoints (05 §3.8). */
@RestController
@RequestMapping("/api/v1/profiles")
class ProfileController {

    private final ProfileReloader reloader;
    private final AuditLog audit;

    ProfileController(ProfileReloader reloader, AuditLog audit) {
        this.reloader = reloader;
        this.audit = audit;
    }

    @PostMapping("/reload")
    ProfileReloader.Reloaded reload(@RequestAttribute(Caller.ATTRIBUTE) Caller caller) {
        return audit.run(
                caller,
                "profiles.reload",
                "profiles",
                reloader::reload,
                done -> new AuditLog.Entry(
                        "profiles " + done.profileVersion(), Map.of("previousVersion", done.previousVersion())));
    }

    @GetMapping("/version")
    ProfileReloader.Current version() {
        return reloader.current();
    }
}
