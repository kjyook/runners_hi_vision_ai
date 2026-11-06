package com.runnershigh.service.observations;

import com.runnershigh.service.shared.ServiceTime;
import java.time.Instant;
import java.util.Objects;
import static com.runnershigh.service.observations.ObservationValues.*;

/** Time arithmetic only. Ownership, one-time nonce and immutable first receipt belong to the server provider. */
public final class ObservationClockCalibration {
    private ObservationClockCalibration() {}
    public record Policy(String version,long maxRoundTripMs,long maxCommitDelayMs,long maxWallJumpMs,
            long profileValidityMs,long maxUncertaintyMs,long timestampResolutionMs,double maxDriftPpm) {
        public Policy {
            if(!ObservationValues.version(version)||!positive(maxRoundTripMs)||!positive(maxCommitDelayMs)
                    ||!count(maxWallJumpMs,0)||!positive(profileValidityMs)||!positive(maxUncertaintyMs)
                    ||!positive(timestampResolutionMs)||!number(maxDriftPpm,0,1_000_000)||maxDriftPpm>=1_000_000)
                throw new IllegalArgumentException("invalid_clock_policy");
        }
    }
    public record Exchange(String serverReceivedAt,String serverSentAt,String serverAssessedAt,
            String challengeExpiresAt,String bindingValidUntil,String clientSentWallAt,String clientReceivedWallAt,
            double clientSentMonoMs,double clientReceivedMonoMs) {}
    public record Measurement(String estimatedServerAtClientReceive,long uncertaintyMs,String validFrom,
            String validUntil,double clientReceivedMonoMs,double maxDriftPpm,String policyVersion) {}
    public static final class InvalidMeasurement extends RuntimeException {
        private final String reason;
        private InvalidMeasurement(String reason) {super(reason);this.reason=reason;}
        public String reason() {return reason;}
    }
    private static boolean positive(long value) {return count(value,1);}
    private static void require(boolean condition,String reason) {if(!condition)throw new InvalidMeasurement(reason);}
    private static long millis(String value) {require(instant(value),"invalid_measurement");return Instant.parse(value).toEpochMilli();}
    private static String canonical(long value) {
        try {String result=ServiceTime.format(Instant.ofEpochMilli(value));require(instant(result),"invalid_measurement");return result;}
        catch(InvalidMeasurement failure){throw failure;}
        catch(RuntimeException failure){throw new InvalidMeasurement("invalid_measurement");}
    }
    public static Measurement calibrate(Policy policy,Exchange exchange) {
        Objects.requireNonNull(policy);Objects.requireNonNull(exchange);
        long received=millis(exchange.serverReceivedAt()),sent=millis(exchange.serverSentAt()),committed=millis(exchange.serverAssessedAt());
        long expires=millis(exchange.challengeExpiresAt()),bindingEnd=millis(exchange.bindingValidUntil());
        long clientSent=millis(exchange.clientSentWallAt()),clientReceived=millis(exchange.clientReceivedWallAt());
        require(received<=sent&&sent<=committed,"clock_discontinuity");
        require(expires>sent,"invalid_measurement");
        require(committed<expires&&committed<bindingEnd,"expired");
        require(number(exchange.clientSentMonoMs(),0,MAX)&&number(exchange.clientReceivedMonoMs(),0,MAX)
                &&exchange.clientReceivedMonoMs()>=exchange.clientSentMonoMs(),"clock_discontinuity");
        double monoElapsed=exchange.clientReceivedMonoMs()-exchange.clientSentMonoMs();
        long wallElapsed=clientReceived-clientSent,serverElapsed=sent-received,commitDelay=committed-sent;
        require(wallElapsed>=0&&Math.abs(wallElapsed-monoElapsed)<=policy.maxWallJumpMs(),"clock_discontinuity");
        require(monoElapsed<=policy.maxRoundTripMs()&&serverElapsed<=monoElapsed+policy.timestampResolutionMs()
                &&commitDelay<=policy.maxCommitDelayMs(),"invalid_round_trip");
        // The client must receive the unpredictable nonce after s2 and before its first commit reaches s4.
        // Client-reported RTT can reject a measurement, but can never shrink this server causal interval.
        long midpoint=sent+commitDelay/2;
        double bound=Math.ceil(commitDelay/2.0+policy.timestampResolutionMs()+0.5);
        require(count(bound,1)&&bound<=policy.maxUncertaintyMs(),"excess_uncertainty");
        final long policyEnd;
        try {policyEnd=Math.addExact(sent,policy.profileValidityMs());}
        catch(ArithmeticException failure){throw new InvalidMeasurement("invalid_measurement");}
        long until=Math.min(bindingEnd,policyEnd);require(until>committed,"expired");
        return new Measurement(canonical(midpoint),(long)bound,canonical(committed),canonical(until),
                exchange.clientReceivedMonoMs(),policy.maxDriftPpm(),policy.version());
    }
}
