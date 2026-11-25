import { useEffect, useState, useSyncExternalStore, type AnchorHTMLAttributes, type MouseEvent, type ReactNode } from "react";

// 작은 경로 라우터(History API). 감독관·학생 화면의 메뉴 이동에만 쓴다. 외부 라이브러리를 추가하지 않는다.

const listeners = new Set<() => void>();
function emit() { for (const l of listeners) l(); }
if (typeof window !== "undefined") window.addEventListener("popstate", emit);

function subscribe(listener: () => void) { listeners.add(listener); return () => { listeners.delete(listener); }; }
const snapshot = () => window.location.pathname + window.location.search;

export function navigate(to: string, replace = false) {
  if (to === snapshot()) return;
  if (replace) window.history.replaceState(null, "", to); else window.history.pushState(null, "", to);
  window.scrollTo(0, 0);
  emit();
}

function useLocation(): string { return useSyncExternalStore(subscribe, snapshot, () => "/"); }

export function usePathname(): string { return useLocation().split("?")[0] ?? "/"; }

export function useSearchParams(): URLSearchParams {
  const loc = useLocation();
  const i = loc.indexOf("?");
  return new URLSearchParams(i < 0 ? "" : loc.slice(i + 1));
}

export function useRouter() {
  return { push: (to: string) => navigate(to), replace: (to: string) => navigate(to, true) };
}

export function Link({ href, children, onClick, ...rest }: AnchorHTMLAttributes<HTMLAnchorElement> & { href: string; children?: ReactNode }) {
  function go(e: MouseEvent<HTMLAnchorElement>) {
    onClick?.(e);
    if (e.defaultPrevented || e.button !== 0 || e.metaKey || e.ctrlKey || e.shiftKey || e.altKey) return;
    e.preventDefault();
    navigate(href);
  }
  return <a href={href} onClick={go} {...rest}>{children}</a>;
}

/** 다른 경로로 바꾼다(렌더 중 이동 방지) */
export function Redirect({ to }: { to: string }) {
  useEffect(() => { navigate(to, true); }, [to]);
  return null;
}

/** 현재 시각(주기 갱신) */
export function useNow(intervalMs: number): Date {
  const [now, setNow] = useState(() => new Date());
  useEffect(() => { const t = setInterval(() => setNow(new Date()), intervalMs); return () => clearInterval(t); }, [intervalMs]);
  return now;
}
