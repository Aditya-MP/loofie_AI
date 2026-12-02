package com.loofie.core.adrights.api;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.loofie.core.adrights.app.AdRightsService;
import com.loofie.core.adrights.app.AdRightsViews;
import com.loofie.core.common.web.Idempotency;
import com.loofie.core.job.domain.Actor;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * F13 partnership ad code and ad rights over HTTP. Permission checks live in {@link AdRightsService}. A job without
 * ad rights, or someone else's, answers 404.
 */
final class AdRightsControllers {

    private AdRightsControllers() {
    }

    record CodeRequest(@NotNull @Size(max = 300) String code) {
    }

    record OpsCodeRequest(@NotNull @Size(max = 300) String code, @NotNull @Size(max = 500) String reason) {
    }

    record ExtensionRequest(@NotNull Integer days) {
    }

    /** The creator: her licences (G-C9) and the code. */
    @RestController
    @RequestMapping("/api/core/creator")
    static class CreatorAdRights {

        private final AdRightsService rights;

        CreatorAdRights(AdRightsService rights) {
            this.rights = rights;
        }

        /** Where her videos are licensed and until when, latest end first. */
        @GetMapping("/ad-rights")
        AdRightsViews.CreatorPage list(Actor actor, @RequestParam(required = false) String after,
                                       @RequestParam(defaultValue = "20") int size) {
            return rights.creatorList(actor, after, size);
        }

        @GetMapping("/jobs/{jobId}/ad-rights")
        AdRightsViews.CreatorLicence view(Actor actor, @PathVariable UUID jobId) {
            return rights.creatorView(actor, jobId);
        }

        /** Paste or correct the partnership ad code (same code again changes nothing). */
        @PutMapping("/jobs/{jobId}/ad-rights/code")
        AdRightsViews.CreatorLicence code(Actor actor, @PathVariable UUID jobId,
                                          @Valid @RequestBody CodeRequest body) {
            return rights.saveCode(actor, jobId, body.code());
        }
    }

    /** The brand: dates, the audited code reveal, extensions (G-B10). */
    @RestController
    @RequestMapping("/api/core/brand/jobs/{jobId}/ad-rights")
    static class BrandAdRights {

        private final AdRightsService rights;
        private final Idempotency idempotency;

        BrandAdRights(AdRightsService rights, Idempotency idempotency) {
            this.rights = rights;
            this.idempotency = idempotency;
        }

        @GetMapping
        AdRightsViews.BrandRights view(Actor actor, @PathVariable UUID jobId) {
            return rights.brandView(actor, jobId);
        }

        /** The code for Ads Manager; every reveal is recorded. */
        @PostMapping("/code/reveal")
        AdRightsViews.Code reveal(Actor actor, @PathVariable UUID jobId) {
            return rights.reveal(actor, jobId);
        }

        /** A money request (it is invoiced): needs an {@code Idempotency-Key}, a retry returns the first answer. */
        @PostMapping("/extensions")
        ResponseEntity<AdRightsViews.ExtensionView> extend(Actor actor, @PathVariable UUID jobId,
                                                           @Valid @RequestBody ExtensionRequest body,
                                                           @RequestHeader(name = Idempotency.HEADER, required = false)
                                                           String key) {
            if (key == null) {
                throw new Idempotency.KeyRequiredException("An ad-rights extension");
            }
            String scope = actor.role().name() + ":" + actor.userId();
            String hash = Idempotency.hash("POST /api/core/brand/jobs/{jobId}/ad-rights/extensions", jobId.toString(),
                    String.valueOf(body.days()));
            Idempotency.Outcome<AdRightsViews.ExtensionView> outcome = idempotency.run(scope, key, hash,
                    AdRightsViews.ExtensionView.class, () -> rights.requestExtension(actor, jobId, body.days()));
            return ResponseEntity.status(outcome.replayed() ? HttpStatus.OK : HttpStatus.CREATED)
                    .header("Idempotent-Replayed", String.valueOf(outcome.replayed()))
                    .body(outcome.value());
        }

        @PostMapping("/extensions/{extensionId}/withdraw")
        AdRightsViews.ExtensionView withdraw(Actor actor, @PathVariable UUID jobId, @PathVariable UUID extensionId) {
            return rights.withdrawExtension(actor, jobId, extensionId);
        }
    }

    /** Ops: any job's rights, the missing-code queue, a code entered for the creator. */
    @RestController
    @RequestMapping("/api/core/ops")
    static class OpsAdRights {

        private final AdRightsService rights;

        OpsAdRights(AdRightsService rights) {
            this.rights = rights;
        }

        @GetMapping("/ad-rights/missing-codes")
        AdRightsViews.MissingPage missing(Actor actor, @RequestParam(required = false) String after,
                                          @RequestParam(defaultValue = "50") int size) {
            return rights.missingCodes(actor, after, size);
        }

        @GetMapping("/jobs/{jobId}/ad-rights")
        AdRightsViews.OpsRights view(Actor actor, @PathVariable UUID jobId) {
            return rights.opsView(actor, jobId);
        }

        @PutMapping("/jobs/{jobId}/ad-rights/code")
        AdRightsViews.OpsRights code(Actor actor, @PathVariable UUID jobId, @Valid @RequestBody OpsCodeRequest body) {
            return rights.opsSetCode(actor, jobId, body.code(), body.reason());
        }
    }
}
