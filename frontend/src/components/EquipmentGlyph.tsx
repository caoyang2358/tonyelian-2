import type { ReactNode } from 'react';

// 设备类型取自设备管理字典。同一图形用于台账、车间示意图和详情。
const shapes: Record<string, ReactNode> = {
  COOLING_UNIT: <><path fill="currentColor" fillOpacity=".12" d="M4 20h36l-4 11H9z"/><path d="M4 20h36l-4 11H9zM6 34h32M9 16V8h27v6M18 8v5m9-5v5"/><path d="m15 16-1 2m6-2 1 2m4-2-1 2m6-2 1 2M11 24q3-2 6 0t6 0t6 0t6 0"/></>,
  COILER: <><path d="M3 32h38M9 31l6-9m18 9-5-9M2 16h10"/><circle cx="22" cy="19" r="12"/><circle cx="22" cy="19" r="8"/><circle cx="22" cy="19" r="3"/></>,
  MATERIAL_FEED: <><path d="m3 17 10-6h25l-9 6zM3 17v4h26l9-6v-4M3 24h26l9-6M3 28h26l9-6M5 32h32"/><circle cx="10" cy="35" r="2"/><circle cx="32" cy="35" r="2"/></>,
  MELTING_FURNACE: <><path d="M8 30V18l6-4h18l5 5v11ZM14 14V7h5v7m5 0 1-9h5l1 9M7 31h32M12 31v3m22-3v3" /><path d="M18 27c-3-4 2-6 2-9 2 3 7 5 5 9z" /></>,
  HOLDING_FURNACE: <><path d="M5 16h33l-4 12H12zM8 16l5-5h19l4 5m-8-5V6h5v6M12 31h23M14 28v5m17-5v5" /><path d="M12 20h20M15 24h13" /></>,
  CASTING_TRACTION: <><path d="M4 9h12l-3 9H8zM10 18v4c0 5 6 7 11 7h18M6 33h34M20 30v3m14-3v3" /><circle cx="23" cy="24" r="3"/><circle cx="33" cy="24" r="3"/></>,
  ROLLING_MILL: <><path d="M4 24h36M6 32V12h13v20m4 0V12h13v20M3 33h37"/>{[12,29].map(x => <g key={x}><circle cx={x} cy="18" r="3.3"/><circle cx={x} cy="27" r="3.3"/></g>)}</>,
  DRAWING_MACHINE: <><path d="M4 28h36v5H4zM4 19h5m6 0 7-3 7 3h11M20 14l4 2-4 3z"/><circle cx="11" cy="22" r="6"/><circle cx="32" cy="20" r="8"/><circle cx="32" cy="20" r="3"/></>,
  DIAMETER_GAUGE: <><path d="M5 22h34M10 33v-5h7V11l4-4h12v6h-9v15h9v5z"/><path d="M29 15v4m0 5v3" strokeDasharray="1 2"/></>,
};
const generic = <><path d="M5 32V17l10 5V12l10 6V6h8l2 26zM3 33h36"/><path d="M10 27h3m6 0h3m6 0h3"/></>;

export function EquipmentGlyph({typeCode, name, size = 32}: {typeCode?: string | null; name?: string | null; size?: number}) {
  return <svg className="equipment-glyph" width={size} height={size} viewBox="0 0 44 40" fill="none"
    stroke="currentColor" strokeWidth="1.8" strokeLinecap="round" strokeLinejoin="round" aria-hidden="true">
    {shapes[typeCode ?? ''] ?? (/冷却|清洗/.test(name ?? '') ? shapes.COOLING_UNIT : generic)}
  </svg>;
}
