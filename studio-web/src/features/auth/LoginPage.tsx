import { useCallback, useEffect, useRef, useState } from 'react';
import { Eye, EyeOff, RefreshCw } from 'lucide-react';
import { useForm } from 'react-hook-form';
import type { Entry } from '@/features/resources/lib/resourceEntry';
import { StudioBrandMark } from '@/layout/AgentSidebar';
import { HOME_HREF } from '@/router';
import { api, errorText, type Actor } from '@/shared/api/client';
import { Button, ErrorMessage, Field, Input } from '@/shared/ui';

export interface LoginPageProps {
  onLogin: (actor?: Actor, entry?: Entry) => void;
}

type Captcha = { challengeId: string; image: string; expiresIn?: number };
const DEFAULT_CAPTCHA_SECONDS = 120;

export function LoginPage({ onLogin }: LoginPageProps) {
  const [challenge, setChallenge] = useState<Captcha & { expiresAt: number }>();
  const request = useRef<AbortController | null>(null);
  const [visible, setVisible] = useState(false);
  const [error, setError] = useState('');
  const [refreshing, setRefreshing] = useState(false);
  const {
    register,
    handleSubmit,
    setValue,
    formState: { isSubmitting },
  } = useForm<{ phone: string; password: string; captcha: string }>();

  const refresh = useCallback(
    async ({ preserveError = false } = {}) => {
      if (request.current) return;
      const controller = new AbortController();
      request.current = controller;
      const requestedAt = Date.now();
      if (!preserveError) setError('');
      setRefreshing(true);
      setChallenge(undefined);
      setValue('captcha', '');
      try {
        const next = await api<Captcha>('/auth/captcha', { signal: controller.signal });
        if (!controller.signal.aborted) {
          const seconds = next.expiresIn ?? DEFAULT_CAPTCHA_SECONDS;
          const ttl = Number.isFinite(seconds) && seconds > 0 ? seconds : DEFAULT_CAPTCHA_SECONDS;
          setChallenge({ ...next, expiresAt: requestedAt + ttl * 1000 });
        }
      } catch (err) {
        if (!controller.signal.aborted) setError(errorText(err));
      } finally {
        if (request.current === controller) {
          request.current = null;
          setRefreshing(false);
        }
      }
    },
    [setValue]
  );

  useEffect(() => {
    document.title = 'AgentStudio · 智能体工作台';
    void refresh();
    return () => {
      request.current?.abort();
      request.current = null;
    };
  }, [refresh]);

  useEffect(() => {
    if (!challenge || isSubmitting) return;
    const refreshIfExpired = (event: MouseEvent) => {
      if (Date.now() < challenge.expiresAt) return;
      // 手动换图由按钮的 click 处理，避免一次按下和松开请求两张图。
      if (
        (event.type === 'mousedown' || event.type === 'click') &&
        event.target instanceof Element &&
        event.target.closest('.captcha, .refresh-link')
      ) return;
      void refresh();
    };
    window.addEventListener('mousemove', refreshIfExpired);
    window.addEventListener('mousedown', refreshIfExpired);
    window.addEventListener('click', refreshIfExpired);
    window.addEventListener('wheel', refreshIfExpired, { passive: true });
    return () => {
      window.removeEventListener('mousemove', refreshIfExpired);
      window.removeEventListener('mousedown', refreshIfExpired);
      window.removeEventListener('click', refreshIfExpired);
      window.removeEventListener('wheel', refreshIfExpired);
    };
  }, [challenge, isSubmitting, refresh]);

  return (
    <main className="login-page">
      <a className="login-brand" href={HOME_HREF}>
        <StudioBrandMark />
        <strong>AgentStudio</strong>
        <span>智能体工作台</span>
      </a>
      <form
        className="login-form"
        onSubmit={handleSubmit(async (values) => {
          if (!challenge || request.current) return;
          if (Date.now() >= challenge.expiresAt) {
            await refresh();
            return;
          }
          setError('');
          try {
            const result = await api<{ actor?: Actor; entry?: Entry }>(
              '/auth/login/password',
              {
                method: 'POST',
                headers: { 'X-Studio-Resource-Entry': '1' },
                body: JSON.stringify({
                  ...values,
                  challengeId: challenge.challengeId,
                }),
              }
            );
            setValue('password', '');
            onLogin(result.actor, result.entry);
          } catch (err) {
            setError(errorText(err));
            await refresh({ preserveError: true });
          }
        })}
      >
        <div className="login-heading">
          <div className="login-symbol" aria-hidden="true">
            <StudioBrandMark />
          </div>
          <div className="login-heading-copy">
            <h1>登录 AgentStudio</h1>
            <p className="subtitle">构建智能体，验证想法。</p>
          </div>
        </div>
        <div className="stack">
          <Field label="手机号">
            <div className="phone-input">
              <span>+86</span>
              <Input
                aria-label="手机号"
                type="tel"
                inputMode="tel"
                autoComplete="username"
                placeholder="请输入手机号"
                required
                pattern="1[0-9]{10}"
                {...register('phone')}
              />
            </div>
          </Field>
          <Field label="密码">
            <div className="password-input">
              <Input
                aria-label="密码"
                type={visible ? 'text' : 'password'}
                autoComplete="current-password"
                placeholder="请输入密码"
                required
                {...register('password')}
              />
              <Button
                variant="ghost"
                size="icon"
                aria-label={visible ? '隐藏密码' : '显示密码'}
                onClick={() => setVisible((value) => !value)}
              >
                {visible ? <EyeOff /> : <Eye />}
              </Button>
            </div>
          </Field>
          <Field label="图形验证码" hint="不区分大小写，有效期 2 分钟。">
            <div className="captcha-row">
              <Input
                aria-label="图形验证码"
                autoComplete="off"
                placeholder="输入验证码"
                maxLength={8}
                readOnly={!challenge || isSubmitting}
                required
                {...register('captcha')}
              />
              <button
                type="button"
                className="captcha"
                aria-label="刷新验证码"
                disabled={refreshing || isSubmitting}
                onClick={() => void refresh()}
              >
                {challenge ? (
                  <img src={challenge.image} alt="图形验证码图片" />
                ) : (
                  <RefreshCw className={refreshing ? 'spin' : ''} />
                )}
              </button>
            </div>
          </Field>
          <Button
            variant="ghost"
            className="refresh-link"
            disabled={refreshing || isSubmitting}
            onClick={() => void refresh()}
          >
            看不清，换一张
          </Button>
          <ErrorMessage message={error} />
          <Button
            loading={isSubmitting}
            loadingLabel="正在登录…"
            variant="default"
            type="submit"
            disabled={isSubmitting || !challenge}
          >
            {isSubmitting ? '正在登录…' : '登录'}
          </Button>
        </div>
      </form>
      <p className="login-footer">AgentStudio · 智能体工作台</p>
    </main>
  );
}
