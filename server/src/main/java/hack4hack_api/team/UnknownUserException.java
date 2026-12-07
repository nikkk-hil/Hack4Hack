package hack4hack_api.team;

import org.springframework.http.HttpStatus;

import hack4hack_api.common.exception.ApiException;

public class UnknownUserException extends ApiException {
    public UnknownUserException() {
        super(HttpStatus.UNAUTHORIZED, "UNKNOWN_USER", "An active user is required.");
    }
}
