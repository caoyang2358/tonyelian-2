import {useEffect, useRef} from 'react';
import {createPortal} from 'react-dom';

/** 打开中的弹窗栈：Esc 只关最上面那一层，嵌套时不会一按就全关掉。 */
const dialogStack: symbol[] = [];

/**
 * 生产记录模块的通用浮层弹窗。
 *
 * <p>会议要求的落地形式：点任务看详情、点按钮登记、点「新建」填表，都在当前页面上弹出
 * 一个独立的浮层，关掉就回到原来的列表——操作入口不再堆到页面底部、也不需要往下滚动去找。
 * 样式细节（配色、圆角）由负责美化的同学统一调整，这里只保证结构：遮罩、标题栏、内容区、滚动。</p>
 */
export function Dialog({title, subtitle, width = 880, onClose, children}: {
  title: string;
  subtitle?: string | null;
  /** 弹窗最大宽度（px）：详情类内容多给宽一点，单表单窄一点。 */
  width?: number;
  onClose: () => void;
  children: React.ReactNode;
}) {
  const token = useRef<symbol>(Symbol('dialog'));
  const panelRef = useRef<HTMLDivElement>(null);
  const closeRef = useRef(onClose);
  closeRef.current = onClose;

  // 打开时锁住页面滚动，并把焦点移进弹窗；关闭时按打开顺序还原，嵌套多层也不会错。
  useEffect(() => {
    const current = token.current;
    dialogStack.push(current);
    const previousOverflow = document.body.style.overflow;
    const previousFocus = document.activeElement instanceof HTMLElement
      ? document.activeElement : null;
    document.body.style.overflow = 'hidden';
    panelRef.current?.focus();

    return () => {
      const index = dialogStack.lastIndexOf(current);
      if (index >= 0) dialogStack.splice(index, 1);
      // 只有最外层（栈已空）才恢复页面滚动，内层关闭不影响外层。
      if (dialogStack.length === 0) document.body.style.overflow = previousOverflow;
      previousFocus?.focus?.();
    };
  }, []);

  // Esc 只由最上层弹窗响应；用 capture 抢占，避免同一事件被多层重复处理。
  useEffect(() => {
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape') return;
      if (dialogStack[dialogStack.length - 1] !== token.current) return;
      event.preventDefault();
      event.stopPropagation();
      closeRef.current();
    };
    window.addEventListener('keydown', onKeyDown, true);
    return () => window.removeEventListener('keydown', onKeyDown, true);
  }, []);

  return createPortal(
    <div className="prod-dialog-mask" role="presentation"
      onMouseDown={event => {
        // 只有按在遮罩本身（不是弹窗内部、也不是从内部拖到遮罩上松手）才关闭。
        if (event.target !== event.currentTarget) return;
        closeRef.current();
      }}>
      <div className="prod-dialog" role="dialog" aria-modal="true" aria-label={title}
        tabIndex={-1} ref={panelRef} style={{maxWidth: width}}>
        <div className="prod-dialog-head">
          <div>
            <h2>{title}{subtitle && <small className="panel-count">{subtitle}</small>}</h2>
          </div>
          <button type="button" className="prod-dialog-close" aria-label="关闭"
            onClick={() => closeRef.current()}>×</button>
        </div>
        <div className="prod-dialog-body">{children}</div>
      </div>
    </div>,
    document.body,
  );
}
