package com.app.persistence.repository;

import com.app.common.entity.AuthSession;
import com.app.common.auth.AuthenticationProtocol;
import org.bson.types.ObjectId;
import org.springframework.data.mongodb.repository.MongoRepository;
import org.springframework.stereotype.Repository;
import org.springframework.data.mongodb.repository.Query;
import org.springframework.data.mongodb.repository.Update;

import java.time.Instant;

@Repository
public interface AuthSessionRepository extends MongoRepository<AuthSession, String> {

    /** Deletes every session of a user ("sign out everywhere"). Collection scan: no index on userId by design. */
    long deleteByUserId(ObjectId userId);

    /** Never upsert or replace a session; compare its current tenant, owner and live expiry. */
    @Query("{ '_id': ?0, 'userId': ?1, 'activeOrganizationId': ?2, 'expiresAt': { '$gt': ?3 }, 'authenticationProtocol': ?5, 'authenticationGrantEpoch': ?6 }")
    @Update("{ '$set': { 'activeOrganizationId': ?4 } }")
    long switchLiveOrganization(String sessionId, ObjectId userId, String expectedOrganizationId,
                                Instant now, String organizationId, AuthenticationProtocol protocol, String grantEpoch);
}
