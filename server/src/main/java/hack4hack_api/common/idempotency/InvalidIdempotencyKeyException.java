package hack4hack_api.common.idempotency;

import org.springframework.http.HttpStatus;

import hack4hack_api.common.exception.ApiException;

public class InvalidIdempotencyKeyException extends ApiException {
    public InvalidIdempotencyKeyException() {
        super(HttpStatus.BAD_REQUEST, "INVALID_IDEMPOTENCY_KEY",
                "Provide a nonblank Idempotency-Key of at most 255 characters.");
    }
}
