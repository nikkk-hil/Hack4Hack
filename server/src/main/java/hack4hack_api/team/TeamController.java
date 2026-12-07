package hack4hack_api.team;

import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import hack4hack_api.team.dto.CreateTeamRequest;
import hack4hack_api.team.dto.TeamResponse;
import jakarta.validation.Valid;

@RestController 
@RequestMapping("/api/v1/hackathons")
public class TeamController {
    private final TeamService teamService;

    public TeamController(TeamService teamService){
        this.teamService = teamService;
    }

    @PostMapping("/{id}/teams")
    public ResponseEntity<TeamResponse> createTeam(
        @PathVariable UUID id, 
        @RequestHeader("X-User-Id") UUID userId,
        @RequestHeader("Idempotency-Key") String idempotencyKey,
        @Valid @RequestBody CreateTeamRequest teamReq
    ){
        TeamResponse result = teamService.createTeam(userId, id, idempotencyKey, teamReq);
        return ResponseEntity.status(HttpStatus.CREATED).body(result);
    }
}
