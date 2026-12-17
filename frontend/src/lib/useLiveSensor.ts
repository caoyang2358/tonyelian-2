import { useEffect, useState } from 'react';
import { api, ApiError } from './api';
import type { SensorDetail, SensorLatestReading } from './api';

type SensorView = {
  sensorId: string | null;
  detail: SensorDetail | null;
  readings: Record<string, SensorLatestReading>;
  error: string | null;
};

const empty: SensorView = {sensorId: null, detail: null, readings: {}, error: null};

export const limitLabels: Record<string, string> = {
  ALARM: '报警', WARNING: '预警', NORMAL: '正常', UNKNOWN: '阈值未配置',
};

/** 设备档案和组网只轮询当前展开的测点，切换时取消上一组请求。 */
export function useLiveSensor(sensorId: string | null, revision = 0) {
  const [view, setView] = useState<SensorView>(empty);
  useEffect(() => {
    setView(empty);
    if (!sensorId) return;
    const controller = new AbortController();
    const {signal} = controller;
    let loading = false;
    let detail: SensorDetail | null = null;

    async function load() {
      if (loading || !sensorId || signal.aborted) return;
      loading = true;
      try {
        detail ??= (await api.sensorDetail(sensorId, signal)).data;
        const results = await Promise.allSettled(detail.parameters.map(parameter =>
          api.sensorLatest(parameter.parameterId, signal)));
        if (signal.aborted) return;
        const readings: Record<string, SensorLatestReading> = {};
        for (const result of results) {
          if (result.status === 'fulfilled') readings[result.value.data.parameterId] = result.value.data;
        }
        setView({sensorId, detail, readings, error: null});
      } catch (error) {
        if (!signal.aborted) setView({...empty, sensorId, error: error instanceof ApiError ? error.message : '测点详情读取失败。'});
      } finally {
        loading = false;
      }
    }
    const refresh = () => { if (!document.hidden) void load(); };
    void load();
    const timer = window.setInterval(refresh, 10_000);
    document.addEventListener('visibilitychange', refresh);
    return () => {
      controller.abort();
      window.clearInterval(timer);
      document.removeEventListener('visibilitychange', refresh);
    };
  }, [sensorId, revision]);

  const current = sensorId === view.sensorId ? view : empty;
  return {...current, loading: Boolean(sensorId && !current.detail && !current.error)};
}
