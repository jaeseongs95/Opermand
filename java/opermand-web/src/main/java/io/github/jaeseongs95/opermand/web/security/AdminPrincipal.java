package io.github.jaeseongs95.opermand.web.security;

import java.security.Principal;
import java.util.Objects;

import io.github.jaeseongs95.opermand.domain.device.DeviceTokenId;

/**
 * Authenticated principal on the Opermand 3.0.0 admin port (stage 4 design A.3, B-2).
 * Distinguishes fixed admin bearer tokens ({@link OwnerToken}), browser sessions ({@link OwnerSession}),
 * and scoped device tokens ({@link Device}).
 */
public sealed interface AdminPrincipal extends Principal permits
    AdminPrincipal.OwnerToken,
    AdminPrincipal.OwnerSession,
    AdminPrincipal.OperatorToken,
    AdminPrincipal.ViewerToken,
    AdminPrincipal.Device {

    /** Canonical owner identifier string used for audit attribution and staged artifact ownership. */
    String ownerIdentity();

    record OwnerToken() implements AdminPrincipal {
        @Override
        public String getName() {
            return "owner:token";
        }

        @Override
        public String ownerIdentity() {
            return "owner";
        }
    }

    record OperatorToken() implements AdminPrincipal {
        @Override
        public String getName() {
            return "operator:token";
        }

        @Override
        public String ownerIdentity() {
            return "operator";
        }
    }

    record ViewerToken() implements AdminPrincipal {
        @Override
        public String getName() {
            return "viewer:token";
        }

        @Override
        public String ownerIdentity() {
            return "viewer";
        }
    }

    record OwnerSession(String subject) implements AdminPrincipal {
        public OwnerSession {
            Objects.requireNonNull(subject, "subject");
            if (subject.isBlank()) {
                throw new IllegalArgumentException("OwnerSession subject must not be blank");
            }
        }

        @Override
        public String getName() {
            return "owner:" + subject;
        }

        @Override
        public String ownerIdentity() {
            return "owner";
        }
    }

    record Device(DeviceTokenId tokenId, String deviceName) implements AdminPrincipal {
        public Device {
            Objects.requireNonNull(tokenId, "tokenId");
            Objects.requireNonNull(deviceName, "deviceName");
        }

        @Override
        public String getName() {
            return "device:" + tokenId.value();
        }

        @Override
        public String ownerIdentity() {
            return "device:" + tokenId.value();
        }
    }
}
