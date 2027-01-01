package com.app.common.entity;

import lombok.Data;
import org.bson.types.ObjectId;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import com.app.common.constant.CollectionNames;
import com.app.common.auth.AuthenticationProtocol;

import java.time.Instant;

@Data
@Document(collection = CollectionNames.AUTH_SESSIONS)
public class AuthSession {

    /**
     * Lower-case hex SHA-256 of the session token that is sent in the cookie. The raw token is never stored,
     * so a database leak does not yield usable sessions. Lookups use the built-in {@code _id} index.
     */
    @Id
    private String id;

    private ObjectId userId;
    private String activeOrganizationId;
    /** Protocol and grant epoch stamped only by successful sign-in; legacy rows are not migrated in place. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private AuthenticationProtocol authenticationProtocol;
    @com.fasterxml.jackson.annotation.JsonIgnore
    @lombok.ToString.Exclude
    private String authenticationGrantEpoch;

    /** Expiry instant. A TTL index on this field may be added in the future (intentionally not indexed today). */
    private Instant expiresAt;

    @CreatedDate
    private Instant createdAt;
}
