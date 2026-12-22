import { create } from "zustand";

export interface SidecarPingResponse {
  pong: boolean;
  timestamp: string;
}

export interface SidecarInfoResponse {
  name: string;
  version: string;
  protocol: string;
  java_version: string;
  java_vendor: string;
  os_name: string;
  os_arch: string;
  hmcl_headless: boolean;
  cache_dir: string;
  cache_repository_initialized: boolean;
  javafx_base_present: boolean;
  javafx_graphics_present: boolean;
}

interface SidecarState {
  status: "idle" | "loading" | "ok" | "error";
  lastPing: SidecarPingResponse | null;
  lastInfo: SidecarInfoResponse | null;
  error: string | null;
  setLoading: () => void;
  setPingResult: (result: SidecarPingResponse) => void;
  setInfoResult: (result: SidecarInfoResponse) => void;
  setError: (message: string) => void;
}

export const useSidecarStore = create<SidecarState>((set) => ({
  status: "idle",
  lastPing: null,
  lastInfo: null,
  error: null,
  setLoading: () => set({ status: "loading", error: null }),
  setPingResult: (lastPing) => set({ status: "ok", lastPing, error: null }),
  setInfoResult: (lastInfo) => set({ status: "ok", lastInfo, error: null }),
  setError: (error) => set({ status: "error", error }),
}));
