package hack4hack_api.team;

import java.util.Map;
import java.util.UUID;

import org.postgresql.util.PSQLException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import hack4hack_api.common.audit.AuditRepository;
import hack4hack_api.common.idempotency.Idempotency;
import hack4hack_api.common.idempotency.IdempotencyKeyReusedException;
import hack4hack_api.common.idempotency.IdempotencyRepository;
import hack4hack_api.common.idempotency.InvalidIdempotencyKeyException;
import hack4hack_api.common.idempotency.RequestHasher;
import hack4hack_api.common.outbox.OutboxRepository;
import hack4hack_api.hackathon.Hackathon;
import hack4hack_api.hackathon.HackathonNotFoundException;
import hack4hack_api.hackathon.HackathonRepository;
import hack4hack_api.hackathon.RegistrationNotOpenException;
import hack4hack_api.team.dto.CreateTeamRequest;
import hack4hack_api.team.dto.TeamResponse;
import tools.jackson.databind.json.JsonMapper;

@Service
public class TeamService {

    private final HackathonRepository hackathonRepository;
    private final TeamRepository teamRepository;
    private final IdempotencyRepository idempotencyRepository;
    private final AuditRepository auditRepository;
    private final OutboxRepository outboxRepository;
    private final JsonMapper jsonMapper;

    public TeamService(HackathonRepository hackathonRepository,
                       TeamRepository teamRepository,
                       IdempotencyRepository idempotencyRepository,
                       AuditRepository auditRepository,
                       OutboxRepository outboxRepository,
                       JsonMapper jsonMapper) {
        this.hackathonRepository = hackathonRepository;
        this.teamRepository = teamRepository;
        this.idempotencyRepository = idempotencyRepository;
        this.auditRepository = auditRepository;
        this.outboxRepository = outboxRepository;
        this.jsonMapper = jsonMapper;
    }

    @Transactional
    public TeamResponse createTeam(UUID userId, UUID hackathonId,
                                   String idempotencyKey, CreateTeamRequest request) {
        
        if (!teamRepository.isActiveUser(userId)) {
            throw new UnknownUserException();
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()
                || idempotencyKey.codePointCount(0, idempotencyKey.length()) > 255) {
            throw new InvalidIdempotencyKeyException();
        }

        String name = request.name().trim();
        String description = request.description() == null ? null : request.description().trim();
        String hash = RequestHasher.forCreateTeam(hackathonId, name, description);
        
        // 1. claim the key; if someone owns it: replay, or reject on a hash mismatch
        boolean claimed = idempotencyRepository.claim(userId, idempotencyKey, RequestHasher.CREATE_TEAM, hash);
        if (!claimed) {
            Idempotency stored = idempotencyRepository.find(userId, idempotencyKey)
                    .orElseThrow(() -> new IllegalStateException("Idempotency row vanished"));

            boolean isHashSame = hash.equals(stored.requestHash());
            if (isHashSame)
                return jsonMapper.readValue(stored.responseBody(), TeamResponse.class);
            else 
                throw new IdempotencyKeyReusedException();
        }

        Hackathon h = hackathonRepository.findById(hackathonId).orElseThrow(() -> new HackathonNotFoundException(hackathonId));
        
        // 3. is registration open? (409)
        if (!hackathonRepository.isRegistrationOpen(hackathonId))
            throw new RegistrationNotOpenException();
        
        // 4. is the user a participant? (403)
        if (!teamRepository.isParticipant(hackathonId, userId))
            throw new NotAParticipantException();

        // 5. is the user already on a team? (409)
        if (teamRepository.isOnTeam(hackathonId, userId))
            throw new UserAlreadyHasTeamException();

        // 6. is the team name taken? (409)
        if (teamRepository.teamNameExists(hackathonId, name))
            throw new TeamNameExistsException();

        // 7 + 8. insert the team, then the leader's membership (translate unique violations)
        Team team;
        try {
            team = teamRepository.insertTeam(hackathonId, name, description, userId);
            teamRepository.insertTeamMembership(hackathonId, team.id(), userId);
        } catch (DuplicateKeyException ex) {
            String constraint = violatedConstraint(ex);

            if ("uq_hackathon_team_name_lower".equals(constraint))
                throw new TeamNameExistsException();

            if ("uq_membership_hackathon_user".equals(constraint))
                throw new UserAlreadyHasTeamException();

            throw ex;   // some other violation: let it become a 500
        }

        String metadata = jsonMapper.writeValueAsString(Map.of(
        "teamName", team.name(),
        "idempotencyKey", idempotencyKey));

        String payload = jsonMapper.writeValueAsString(Map.of(
                "teamId", team.id(),
                "hackathonId", hackathonId,
                "name", team.name(),
                "leaderUserId", userId,
                "status", team.status(),
                "memberCount", 1));

        // 9. audit row
        auditRepository.insert(userId, team.id(), hackathonId, "TEAM_CREATED", metadata);
        // 10. outbox row
        outboxRepository.insert("TEAM_CREATED", "TEAM", team.id(), hackathonId, payload);

        // 11. save the result on the claim row
        TeamResponse response = TeamResponse.from(team);
        idempotencyRepository.saveResult(userId, idempotencyKey, 201, jsonMapper.writeValueAsString(response));
        return response;

    }

    private static String violatedConstraint(DuplicateKeyException ex) {
        Throwable cause = ex.getMostSpecificCause();
        if (cause instanceof PSQLException pg && pg.getServerErrorMessage() != null) {
            return pg.getServerErrorMessage().getConstraint();
        }
        return null;
    }
}
