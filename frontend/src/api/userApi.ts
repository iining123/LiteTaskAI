import request from "../utils/request";

/** Current-user API client: identity, profile, and avatar upload. */

export type CurrentIdentity = {
  userId: string;
  email: string;
  displayName?: string;
  status?: string;
  avatarFileId?: string;
  avatarUrl?: string;
  timezone?: string;
  locale?: string;
};

export type UserProfile = {
  userId: string;
  displayName?: string;
  avatarFileId?: string;
  avatarUrl?: string;
  timezone?: string;
  locale?: string;
  createdAt?: string;
  updatedAt?: string;
};

export type UpdateMyProfileParams = {
  displayName?: string;
  avatarFileId?: string;
  timezone?: string;
  locale?: string;
};

export type UploadedAvatar = {
  fileId: string;
  filename?: string;
  contentType?: string;
  size?: number;
  sha256?: string;
  category?: string;
  uploadedBy?: string;
  uploadedAt?: string;
};

/** Returns the authenticated user's identity (email, display name). */
export const getCurrentIdentity = () => {
  return request.get("/auth/me") as Promise<CurrentIdentity>;
};

/** Returns the authenticated user's profile settings. */
export const getMyProfile = () => {
  return request.get("/users/me") as Promise<UserProfile>;
};

/** Updates the authenticated user's profile settings. */
export const updateMyProfile = (data: UpdateMyProfileParams) => {
  return request.patch("/users/me", data) as Promise<UserProfile>;
};

/**
 * Uploads an avatar image for the current user.
 * Throws if the upload succeeds without returning a usable file id.
 */
export const uploadAvatar = async (file: File): Promise<UploadedAvatar> => {
  const formData = new FormData();
  formData.append("file", file);

  const uploaded = (await request.post(
    "/files/avatars",
    formData
  )) as UploadedAvatar;

  if (!uploaded?.fileId) {
    console.log("Unexpected upload avatar response:", uploaded);
    throw new Error("Upload succeeded but no file id was returned.");
  }

  return uploaded;
};
