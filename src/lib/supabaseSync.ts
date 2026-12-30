import { createClient } from "@supabase/supabase-js";
import project from "../../config/supabase.json";

export type SupabaseRequest = {
  action: "login" | "signup" | "refresh" | "select" | "upsert" | "changes" | "deleteDevice";
  email?: string; password?: string; refreshToken?: string;
  session?: { accessToken: string; userId: string };
  after?: string; device?: string; document?: unknown;
  versions?: Record<string, string>;
};

// Native secure storage owns the refresh token. Each call runs in the same
// Supabase project on both platforms, including background syncs.
export async function execute(request: SupabaseRequest) {
  const { action, session } = request;
  const client = createClient(project.url, project.publishableKey, {
    auth: { persistSession: false, detectSessionInUrl: false, autoRefreshToken: false },
    ...(session && { accessToken: async () => session.accessToken }),
  });
  if (action === "select" || action === "upsert" || action === "changes" || action === "deleteDevice") {
    if (!session) throw new Error("请先登录 Supabase");
    const table = client.from("user_sync");
    if (action === "deleteDevice") {
      if (!session.userId || !request.device || !/^[\da-f]{8}-(?:[\da-f]{4}-){3}[\da-f]{12}$/i.test(request.device)) {
        throw new Error("缺少有效的账号或本机设备 ID");
      }
      const { error } = await table.delete().eq("user_id", session.userId).eq("device_id", request.device);
      if (error) throw new Error(error.message);
      // RLS can make a denied DELETE look like a successful no-op. Confirm
      // absence while the app still has the credentials needed to retry.
      const result = await client.from("user_sync").select("device_id")
        .eq("user_id", session.userId).eq("device_id", request.device).maybeSingle();
      if (result.error || result.data) throw new Error("无法确认本机同步记录已删除");
      return {};
    }
    if (action === "upsert") {
      const { error } = await table.upsert({
        user_id: session.userId, device_id: request.device, sync_data: request.document,
      }, { onConflict: "user_id,device_id" });
      if (error) throw new Error(error.message);
      return {};
    }
    if (action === "changes") {
      if (!request.device) throw new Error("缺少本机设备编号");
      // Only read the server's version stamps on idle checks. Comparing them
      // per device avoids clock skew and never reacts to our own uploads.
      const devices: string[] = [];
      let after = "";
      for (;;) {
        let query = table.select("device_id,updated_at").eq("user_id", session.userId)
          .neq("device_id", request.device);
        if (after) query = query.gt("device_id", after);
        const { data, error } = await query.order("device_id").limit(100);
        if (error) throw new Error(error.message);
        for (const row of data) {
          if (!row.device_id || row.device_id <= after || !row.updated_at) throw new Error("云端设备版本无效");
          after = row.device_id;
          if (row.updated_at !== request.versions?.[row.device_id]) devices.push(row.device_id);
        }
        if (data.length < 100) return { devices };
      }
    }
    let query = table.select("device_id,sync_data,updated_at").eq("user_id", session.userId);
    if (request.device) query = query.eq("device_id", request.device);
    if (request.after) query = query.gt("device_id", request.after);
    const { data, error } = await query.order("device_id").limit(1).maybeSingle();
    if (error) throw new Error(error.message);
    return data ?? {};
  }
  const credentials = { email: request.email?.trim() ?? "", password: request.password ?? "" };
  const { data, error } = action === "refresh"
    ? await client.auth.refreshSession({ refresh_token: request.refreshToken ?? "" })
    : action === "signup" ? await client.auth.signUp(credentials)
    : await client.auth.signInWithPassword(credentials);
  if (error) throw new Error(error.message);
  if (!data.session) throw new Error(action === "signup" ? "请查看邮箱中的确认链接，确认后登录。" : "登录已过期，请重新登录。");
  return {
    refreshToken: data.session.refresh_token,
    accessToken: data.session.access_token,
    expiresAt: data.session.expires_at,
    userId: data.session.user.id,
  };
}
