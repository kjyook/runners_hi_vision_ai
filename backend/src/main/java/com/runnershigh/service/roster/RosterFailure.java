package com.runnershigh.service.roster;

public final class RosterFailure extends RuntimeException {
    private final int status;
    public RosterFailure(int status, String code) { super(code); this.status = status; }
    public int status() { return status; }
}
