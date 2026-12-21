package shop.coffee;

import org.springframework.http.HttpStatus;

class Problem extends RuntimeException {
    final HttpStatus status;
    final String code;

    Problem(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    static Problem insufficientStock() {
        return new Problem(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK", "Requested quantity is not available.");
    }
}
