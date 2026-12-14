package com.runnershigh.service.evidence;

import com.runnershigh.service.access.SessionBoundTransactions;
import com.runnershigh.service.auth.AccountPrincipal;
import com.runnershigh.service.reports.SessionReportReadService;
import jakarta.servlet.http.HttpSession;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.stereotype.Service;
import static com.runnershigh.service.aggregation.AggregationSupport.records;
import static com.runnershigh.service.observations.ObservationValues.*;

@Service
@LegacyPhotoTransferFixtureOnly
@ConditionalOnProperty(prefix="rhv.evidence",name="enabled",havingValue="true")
final class TeacherEvidenceReadService {
    private final SessionReportReadService reports;
    private final SessionBoundTransactions transactions;
    private final MysqlEvidenceRepository assets;
    private final SessionEvidenceService evidence;
    private final EvidenceBlobStore blobs;
    private final Function<String,EvidencePolicy> policies;

    TeacherEvidenceReadService(SessionReportReadService reports,SessionBoundTransactions transactions,
            MysqlEvidenceRepository assets,SessionEvidenceService evidence,EvidenceBlobStore blobs,
            @Qualifier("evidenceFacilityPolicies") Function<String,EvidencePolicy> policies){
        this.reports=reports;
        this.transactions=transactions;
        this.assets=assets;
        this.evidence=evidence;
        this.blobs=blobs;
        this.policies=policies;
    }

    Map<String,Object> read(AccountPrincipal actor,HttpSession session,String facilityId,String serviceDate,
            String studentId,String reportId,Long revision,String evidenceId,String contentHash){
        if(!id(evidenceId)||!hash(contentHash))return failure("invalid_request");
        var report=reports.readStudentRevision(actor,session,facilityId,serviceDate,studentId,reportId,revision);
        switch((String)report.get("status")){
            case "invalid_request": return failure("invalid_request");
            case "forbidden": return failure("unauthenticated".equals(report.get("reason"))?"unauthenticated":"forbidden");
            case "not_found": return failure("not_found");
            case "available": break;
            default: return failure("dependency_failure");
        }
        try{
            var documents=records(object(report.get("report")).get("reports"));
            var document=documents.stream().filter(row->reportId.equals(row.get("reportId"))&&revision.equals(row.get("revision"))
                    &&studentId.equals(object(row.get("facts")).get("studentId"))).findFirst().orElseThrow();
            var refs=records(document.get("evidenceRefs")).stream().filter(ref->evidenceId.equals(ref.get("evidenceId"))
                    &&contentHash.equals(ref.get("contentHash"))).toList();
            if(refs.isEmpty())return failure("not_found");
            if(refs.size()!=1)return failure("dependency_failure");
            var stored=transactions.execute(actor,session,"evidence.read",facilityId,studentId,
                    ctx->assets.findReportAsset(ctx,facilityId,serviceDate,studentId,reportId,revision,evidenceId,contentHash));
            if(stored==null)return failure("not_found");
            var binding=EvidenceMetadata.binding(stored.asset());
            var usage=map("purpose","report_evidence","targetRef",map("kind","report","reportId",reportId,"revision",revision));
            // The report reference is a locator. The kernel verifies the selected intent, canonical
            // capture and asset target under current authority, including after reading the file.
            var result=evidence.read(actor,session,map("binding",binding,"usage",usage),
                    (String)stored.asset().get("assetId"),Objects.requireNonNull(policies.apply(facilityId)),blobs,
                    ()->{throw new IllegalStateException("read_cannot_allocate_id");});
            if("ok".equals(result.get("status")))return result;
            return failure(switch((String)result.get("reason")){
                case "unauthenticated" -> "unauthenticated";
                case "not_authorized" -> "forbidden";
                case "evidence_not_selected" -> "not_found";
                case "asset_unavailable","asset_metadata_conflict","capture_unavailable" -> "asset_unavailable";
                default -> "dependency_failure";
            });
        }catch(AuthenticationException denied){
            return failure("unauthenticated");
        }catch(AccessDeniedException denied){
            return failure("forbidden");
        }catch(RuntimeException unavailable){
            return failure("dependency_failure");
        }
    }

    private static Map<String,Object> failure(String code){
        return map("code",code);
    }
}
