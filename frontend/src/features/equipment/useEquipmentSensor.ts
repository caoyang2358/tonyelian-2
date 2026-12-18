import {api} from '../../lib/api';
import {useEquipmentResource} from './useEquipmentResource';

/** 测点配置和最新值一起同步，配置变更与读取故障使用设备模块相同的自动恢复策略。 */
export function useEquipmentSensor(sensorId: string | null, revision: number) {
  const resource = useEquipmentResource(['equipment-sensor-detail', sensorId, revision], async signal => {
    const detail = (await api.sensorDetail(sensorId!, signal)).data;
    const values = await Promise.all(detail.parameters.map(parameter => api.sensorLatest(parameter.parameterId, signal)));
    return {detail, readings: Object.fromEntries(values.map(value => [value.data.parameterId, value.data]))};
  }, {enabled: Boolean(sensorId), identity: ['equipment-sensor-detail', sensorId]});
  return {detail: resource.data?.detail ?? null, readings: resource.data?.readings ?? {}, loading: resource.loading, error: resource.error};
}
