import { createContext, useCallback, useContext, useEffect, useRef, useState, type ReactNode } from 'react';
import { api, ApiError, type User } from '../api';
import { onSignedOut } from './stepUp';

type AuthState = {
  me: User | null;
  loading: boolean;
  error: Error | null;
  setMe: (u: User | null) => void;
  refresh: () => Promise<void>;
  logout: () => Promise<void>;
};

const NAME = 'agern.username';
function rememberName(name: string) {
  try {
    localStorage.setItem(NAME, name);
  } catch {
    // Only a hint.
  }
}
/** Who signed in with this browser last; '' when it does not say. */
export function lastName(): string {
  try {
    return localStorage.getItem(NAME) ?? '';
  } catch {
    return '';
  }
}

const AuthContext = createContext<AuthState | null>(null);

export function AuthProvider({ children }: { children: ReactNode }) {
  const [me, setMe] = useState<User | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState<Error | null>(null);

  // Only the last question counts: one may have waited for a code until the user signed out instead.
  const asked = useRef(0);
  const refresh = useCallback(async () => {
    const mine = ++asked.current;
    try {
      const user = await api.me();
      if (mine !== asked.current) return;
      setMe(user);
      setError(null);
    } catch (e) {
      if (mine !== asked.current) return;
      if (e instanceof ApiError && e.status === 401) {
        setMe(null);
        setError(null);
      } else setError(e as Error);
    } finally {
      setLoading(false);
    }
  }, []);

  useEffect(() => {
    void refresh();
  }, [refresh]);

  // Password managers then know whose code the dialog asks for (components/ui/StepUpDialog.tsx).
  const name = me?.username;
  useEffect(() => {
    if (name) rememberName(name);
  }, [name]);

  // The session ended elsewhere (signed out, expired, account closed): asked again, so one stray 401 signs nobody out.
  useEffect(() => {
    onSignedOut(() => void refresh());
    return () => onSignedOut(null);
  }, [refresh]);

  const logout = useCallback(async () => {
    try {
      await api.logout();
    } finally {
      asked.current++;
      setLoading(false);
      setMe(null);
      setError(null);
    }
  }, []);

  return <AuthContext.Provider value={{ me, loading, error, setMe, refresh, logout }}>{children}</AuthContext.Provider>;
}

export function useAuth(): AuthState {
  const c = useContext(AuthContext);
  if (!c) throw new Error('useAuth outside AuthProvider');
  return c;
}

/** The logged-in user; only call below the auth gate. */
export function useMe(): User {
  const { me } = useAuth();
  if (!me) throw new Error('useMe without a user');
  return me;
}
