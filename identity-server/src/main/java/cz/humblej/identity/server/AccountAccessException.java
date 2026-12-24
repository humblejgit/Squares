package cz.humblej.identity.server;

final class AccountAccessException extends RuntimeException {
    private final String code;

    private AccountAccessException(String code) {
        this.code = code;
    }

    static AccountAccessException forStatus(String status) {
        return new AccountAccessException(switch (status) {
            case "BLOCKED" -> "account-blocked";
            case "DELETED" -> "account-deleted";
            case null, default -> "forbidden";
        });
    }

    static AccountAccessException installationRevoked() {
        return new AccountAccessException("installation-revoked");
    }

    String code() {
        return code;
    }
}
