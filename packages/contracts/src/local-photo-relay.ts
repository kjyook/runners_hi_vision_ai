/** Selected photo requests carry reference IDs. Filesystem locations never cross the device boundary. */
export interface LocalPhotoRelayOwner {
  readonly facilityId: string;
  readonly studentId: string;
  readonly deviceId: string;
}

export type LocalPhotoRelaySource = {
  readonly kind: "report";
  readonly facilityId: string;
  readonly studentId: string;
  readonly serviceDate: string;
  readonly reportId: string;
  readonly revision: number;
} | {
  readonly kind: "alert";
  readonly facilityId: string;
  readonly studentId: string;
  readonly alertId: string;
};

export interface LocalPhotoRelayTicket {
  readonly requestId: string;
  readonly expiresAt: string;
}

export interface LocalPhotoRelayOffer extends LocalPhotoRelayTicket, LocalPhotoRelayOwner {
  readonly captureId: string;
  readonly evidenceId: string | null;
  readonly capturedAt: string;
  readonly expectedHash: string | null;
  readonly byteSize: number | null;
}

export type LocalPhotoRelayUnavailable = "permission_required" | "not_found" | "expired";
