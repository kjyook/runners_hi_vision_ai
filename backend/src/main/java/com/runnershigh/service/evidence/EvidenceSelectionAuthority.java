package com.runnershigh.service.evidence;

import com.runnershigh.service.access.SessionBoundTransactions;
import java.util.Map;

/** Internal selected-photo ledger. A public target/request DTO can never supply this capability.
 * Implementations must read the genuine report revision/episode selection in the supplied current
 * transaction, fail closed on missing/unpublished/revoked selections, and never register validators
 * or perform external/file work. Called again during beforeCommit validation. No default provider.
 */
@FunctionalInterface
public interface EvidenceSelectionAuthority {
    boolean selected(SessionBoundTransactions.Context context, Map<String,Object> binding, Map<String,Object> usage);
}
