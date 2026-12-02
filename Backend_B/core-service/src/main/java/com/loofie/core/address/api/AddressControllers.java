package com.loofie.core.address.api;

import java.util.List;
import java.util.UUID;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.loofie.core.address.app.AddressService;
import com.loofie.core.address.app.AddressViews;
import com.loofie.core.job.domain.Actor;

/** G-X1 delivery address over HTTP. Permission checks live in {@link AddressService}. */
final class AddressControllers {

    private AddressControllers() {
    }

    /** @param useSaved take her saved address instead of {@code address}; @param saveForNext keep this one for next time */
    record ConfirmRequest(AddressViews.AddressForm address, Boolean useSaved, Boolean saveForNext, Boolean consent) {
    }

    @RestController
    @RequestMapping("/api/core/creator")
    static class CreatorAddress {

        private final AddressService addresses;

        CreatorAddress(AddressService addresses) {
            this.addresses = addresses;
        }

        @GetMapping("/address")
        AddressViews.AddressForm saved(Actor actor) {
            return addresses.saved(actor);
        }

        @PutMapping("/address")
        AddressViews.AddressForm save(Actor actor, @RequestBody AddressViews.AddressForm body) {
            return addresses.save(actor, body);
        }

        @GetMapping("/jobs/{jobId}/delivery-address")
        AddressViews.CreatorJobAddress forJob(Actor actor, @PathVariable UUID jobId) {
            return addresses.forJob(actor, jobId);
        }

        /** Give or correct the address for this job, with consent. Needed before accepting a physical job. */
        @PutMapping("/jobs/{jobId}/delivery-address")
        AddressViews.CreatorJobAddress confirm(Actor actor, @PathVariable UUID jobId,
                                               @RequestBody ConfirmRequest body) {
            ConfirmRequest b = body == null ? new ConfirmRequest(null, null, null, null) : body;
            return addresses.confirm(actor, jobId, b.address(), Boolean.TRUE.equals(b.useSaved()),
                    Boolean.TRUE.equals(b.saveForNext()), b.consent());
        }
    }

    @RestController
    @RequestMapping("/api/core/brand/jobs/{jobId}/delivery-address")
    static class BrandAddress {

        private final AddressService addresses;

        BrandAddress(AddressService addresses) {
            this.addresses = addresses;
        }

        /** For the courier label, while the product waits to be shipped; every reveal is recorded. */
        @PostMapping("/reveal")
        AddressViews.BrandAddress reveal(Actor actor, @PathVariable UUID jobId) {
            return addresses.reveal(actor, jobId);
        }
    }

    @RestController
    @RequestMapping("/api/core/ops/jobs/{jobId}/delivery-address")
    static class OpsAddress {

        private final AddressService addresses;

        OpsAddress(AddressService addresses) {
            this.addresses = addresses;
        }

        @GetMapping
        List<AddressViews.OpsAddress> view(Actor actor, @PathVariable UUID jobId,
                                           @RequestParam(required = false) String reason) {
            return addresses.opsView(actor, jobId, reason);
        }
    }
}
