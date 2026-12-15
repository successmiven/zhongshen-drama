import { useEffect, useRef, useState } from 'react';

/**
 * 「其他源」的密码门禁。
 *
 * 第一次进入要求设置密码（两次输入一致，至少 4 位）；之后每次进入都要输入密码。
 * 密码只在本机存 scrypt 派生值，忘记就只能清 data.json 里的 otherSource 字段。
 */
export default function OtherGateDialog({ open, onCancel, onUnlocked }) {
  const [configured, setConfigured] = useState(null);
  const [password, setPassword] = useState('');
  const [confirm, setConfirm] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const inputRef = useRef(null);

  useEffect(() => {
    if (!open) return;
    setPassword('');
    setConfirm('');
    setError('');
    setBusy(false);
    window.api.other.state()
      .then(info => setConfigured(Boolean(info?.configured)))
      .catch(() => setConfigured(true));
  }, [open]);

  useEffect(() => {
    if (open && configured !== null) setTimeout(() => inputRef.current?.focus(), 60);
  }, [open, configured]);

  if (!open) return null;

  async function submit(event) {
    event?.preventDefault?.();
    if (busy) return;
    const value = password.trim();
    if (!value) return setError('请输入密码');
    setBusy(true);
    setError('');
    try {
      if (!configured) {
        if (value.length < 4) throw new Error('密码至少 4 位');
        if (value !== confirm.trim()) throw new Error('两次输入的密码不一致');
        await window.api.other.setPassword(value);
        onUnlocked?.();
      } else {
        const result = await window.api.other.verify(value);
        if (!result?.ok) throw new Error('密码不正确');
        onUnlocked?.();
      }
    } catch (err) {
      setError(err.message || '验证失败');
      setBusy(false);
    }
  }

  return (
    <div className="modal-mask" onMouseDown={event => { if (event.target === event.currentTarget) onCancel?.(); }}>
      <form className="modal gate" onSubmit={submit}>
        <div className="modal-title">{configured ? '输入其他源密码' : '为其他源设置密码'}</div>
        <p className="modal-desc">
          {configured
            ? '其他源的内容与红果分开管理，观看记录不会写入「观看记录」。'
            : '第一次进入需要设置一个本机密码，之后每次进入都要输入。密码只保存在这台电脑上。'}
        </p>

        <label className="field-label">{configured ? '密码' : '新密码（至少 4 位）'}</label>
        <input
          ref={inputRef}
          type="password"
          value={password}
          onChange={event => setPassword(event.target.value)}
          placeholder={configured ? '请输入密码' : '设置密码'}
          autoComplete="off"
        />

        {!configured && (
          <>
            <label className="field-label">再输入一次</label>
            <input
              type="password"
              value={confirm}
              onChange={event => setConfirm(event.target.value)}
              placeholder="确认密码"
              autoComplete="off"
            />
          </>
        )}

        {error && <div className="error gate-error">{error}</div>}

        <div className="modal-actions">
          <button type="button" className="btn ghost" onClick={onCancel}>取消</button>
          <button type="submit" className="btn primary" disabled={busy}>
            {busy ? '处理中…' : configured ? '进入' : '设置并进入'}
          </button>
        </div>
      </form>
    </div>
  );
}
