
export type Session = {email: string; token: string; role: "ADMIN" | "DRIVER"; organizationId: string; accountId: string};
export type SignOut = (reason?: string) => void;
