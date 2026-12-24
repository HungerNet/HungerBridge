package com.hungerbridge.common.players;

/** The player of a request does not exist here, or is not online (HTTP 404). */
public final class PlayerException extends Exception {

    private final String code;

    private PlayerException(String code, String message) {
        super(message);
        this.code = code;
    }

    public static PlayerException notFound(PlayerQuery player) {
        return new PlayerException("player_not_found", "This server does not know the player " + player);
    }

    public static PlayerException notOnline(PlayerQuery player) {
        return new PlayerException("player_not_online", "The player " + player + " is not online");
    }

    public String code() {
        return code;
    }
}
