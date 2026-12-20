import React, {useState} from 'react';
import {ErrorNotice, Select, Switch} from '@manager-console/titles/ui.jsx';
import {AmountInput, inputAmount, parseAmount} from './Quota.jsx';
import {formatTime} from './data.js';

const levels = ['minimal','low','medium','high','xhigh'].map((value,i)=>({
  value, label:['最低','低','中','高','极高'][i],
}));
const days = Array.from({length:31}, (_,i)=>({value:String(i+1),label:'每月 '+(i+1)+' 日'}));
const usd = new Intl.NumberFormat('en-US', {style:'currency',currency:'USD',maximumFractionDigits:6});
const amount = (text, saved) => text === inputAmount(saved) ? saved : parseAmount(text);

export function useGeminiSettings(current, onSave) {
  const [draft,setDraft] = useState(null);
  const initial = {
    revision:current?.revision, enabled:current?.enabled, thinkingLevel:current?.thinkingLevel,
    billingCycleDay:current?.billingCycleDay, monthly:inputAmount(current?.monthlyBudgetNanoUsd),
    daily:inputAmount(current?.dailyPlayerLimitNanoUsd), key:'', remove:false,
  };
  const form = draft ?? initial;
  const conflict = form.revision !== current?.revision;
  const monthlyBudgetNanoUsd = amount(form.monthly,current?.monthlyBudgetNanoUsd);
  const dailyPlayerLimitNanoUsd = amount(form.daily,current?.dailyPlayerLimitNanoUsd);
  const invalid = !Number.isSafeInteger(monthlyBudgetNanoUsd) || !Number.isSafeInteger(dailyPlayerLimitNanoUsd);
  const missing = !form.remove && form.enabled && !current?.configured && !form.key.trim();
  const dirty = conflict || Object.keys(initial).some(name=>form[name] !== initial[name]);
  function edit(changes) {
    const next = {...form,...changes};
    setDraft(Object.keys(initial).every(name=>next[name] === initial[name]) ? null : next);
  }
  async function save() {
    const {revision,enabled,thinkingLevel,billingCycleDay,key,remove} = form;
    const body = {revision,enabled:enabled && !remove,thinkingLevel,billingCycleDay,monthlyBudgetNanoUsd,dailyPlayerLimitNanoUsd};
    if (remove || key) body.key = remove ? '' : key.trim();
    await onSave(body);
    setDraft(null);
  }
  return {current,form,edit,conflict,reset:()=>setDraft(null),dirty,save,invalid,missing,remove:form.remove,
    ready:!conflict && !invalid && !missing && (!form.key || Boolean(form.key.trim()))};
}

export function GeminiFields({settings,disabled}) {
  const {current,form,edit,conflict,reset,invalid,missing} = settings;
  if (!current && !conflict) return null;
  if (conflict) return <div className="inline-actions" role="alert">
    <span className="muted">Gemini 设置已在其他位置更改。</span>
    <button className="button secondary" onClick={reset}>放弃草稿并载入最新设置</button>
  </div>;
  if (current.error) return <ErrorNotice error={current.error}/>;
  const budget = current.budget;
  return <section className="settings-section wza-gemini-settings">
    <div className="settings-section-heading"><div><h2>Gemini 接口</h2><p>使用 Google 官方模型 gemini-helium。按美元独立计费。</p></div></div>
    <Switch label="启用 Gemini" value={form.enabled && !form.remove} disabled={disabled || form.remove}
      onChange={enabled=>edit({enabled})} description="启用后玩家可自行选择。额度不足时需手动切换模型。"/>
    <div className="setting-row"><div><strong>思考等级</strong><p>应用于所有 Gemini 请求。</p></div>
      <Select label="Gemini 思考等级" value={form.thinkingLevel} options={levels}
        onChange={thinkingLevel=>edit({thinkingLevel})} disabled={disabled}/></div>
    <dl className="detail-definition">
      <div><dt>密钥状态</dt><dd>{form.remove?'待移除':current.configured?'已配置':'未配置'}</dd></div>
      <div><dt>最近修改</dt><dd>{formatTime(current.updatedAt)}</dd></div>
    </dl>
    <label className="form-group"><span>{current.configured?'替换 Gemini API Key':'Gemini API Key'}</span>
      <input type="password" autoComplete="new-password" value={form.key} maxLength={256}
        disabled={disabled || form.remove} onChange={e=>edit({key:e.target.value})} placeholder="输入 Gemini API Key"/></label>
    {missing && <p className="muted">启用前请先填写 Gemini 密钥。</p>}
    {current.configured && <button className="button quiet" disabled={disabled}
      onClick={()=>edit({remove:!form.remove,key:''})}>{form.remove?'撤销移除':'移除 Gemini 密钥'}</button>}
    <div className="setting-row"><div><strong>账期起始日</strong><p>短月按当月最后一天计算。更改日期保留本期用量。</p></div>
      <Select label="Gemini 账期起始日" value={String(form.billingCycleDay)} options={days}
        onChange={day=>edit({billingCycleDay:Number(day)})} disabled={disabled}/></div>
    <div className="wza-quota-controls">
      <AmountInput label="Gemini 全服每期预算" unit="USD" value={form.monthly} onChange={monthly=>edit({monthly})} disabled={disabled}/>
      <AmountInput label="Gemini 每人日限额" unit="USD" value={form.daily} onChange={daily=>edit({daily})} disabled={disabled}/>
    </div>
    <p className="muted">{invalid?'请输入有效金额，最多保留三位小数。':'日限额于北京时间零点重置。金额为 0 时暂停请求。'}</p>
    {budget && <dl className="detail-definition">
      <div><dt>本期已用</dt><dd>{usd.format(budget.spentNanoUsd/1e9)}</dd></div>
      <div><dt>本期预留</dt><dd>{usd.format(budget.pendingNanoUsd/1e9)}</dd></div>
    </dl>}
    {current.budgetError && <p className="muted">预算账本暂不可用。</p>}
  </section>;
}
