package cn.copper.phase2.sensor;

import cn.copper.phase2.sensor.SensorModels.DeletionBlocker;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * S1-P05 的关联检查。
 *
 * <p>详情里的 {@code deletion} 与删除接口共用这一份实现，避免"页面说能删、接口说不能删"。
 * 每一类都直接读库当前事实，不接受前端传来的"无关联"声明。</p>
 *
 * <p>历史事实与自有配置分两种处理：</p>
 * <ul>
 *   <li><b>阻塞</b>：原始采集记录、预警事件、监测统计、抄表/能耗统计、下级测点。
 *       这些要么是采集侧事实、要么是别的模块的统计产物，随测点删掉会让历史无法解释。</li>
 *   <li><b>随删</b>：组网布局节点及连线、参数定义、未被业务引用的全部规则版本、测点自有扩展档案。
 *       配置快照写入删除留痕，不能仅因修改过阈值就永久锁住误建测点。</li>
 * </ul>
 *
 * <p>原始采集记录按 {@code sensor_code} 统计：原始表没有外键，这是两张表之间唯一的连接键，
 * 也是删除后唯一会留下孤儿数据的地方。</p>
 */
@Component
public class SensorReferenceChecker {

    private final SensorRepository repository;

    public SensorReferenceChecker(SensorRepository repository) {
        this.repository = repository;
    }

    /** 按测点身份检查；返回空列表表示可以删除。 */
    public List<DeletionBlocker> blockers(long sensorId, String sensorCode) {
        List<DeletionBlocker> blockers = new ArrayList<>();

        long collection = repository.countCollection(sensorCode);
        if (collection > 0) {
            blockers.add(new DeletionBlocker("COLLECTION_DATA", collection,
                    "该测点已有 " + collection + " 条原始采集记录。删掉会让这些数据失去归属，"
                            + "编码 " + sensorCode + " 因此不能再被复用；请改为停用。"));
        }

        long events = repository.countAlertEvents(sensorId);
        if (events > 0) {
            blockers.add(new DeletionBlocker("ALERT_EVENT", events,
                    "该测点或其参数已产生 " + events + " 条预警事件，事件需要指向它依据的测点；"
                            + "请改为停用。"));
        }

        long monitor = repository.countMonitor(sensorId);
        if (monitor > 0) {
            blockers.add(new DeletionBlocker("MONITOR", monitor,
                    "该测点已有 " + monitor + " 条监测统计记录，属于监测模块的产物，"
                            + "本模块不代为清理。"));
        }

        long energy = repository.countEnergy(sensorId);
        if (energy > 0) {
            blockers.add(new DeletionBlocker("ENERGY", energy,
                    "该测点已有 " + energy + " 条抄表或能耗统计记录，删除会改变历史能耗口径，请保留测点并停用。"));
        }

        long children = repository.countChildSensors(sensorId);
        if (children > 0) {
            blockers.add(new DeletionBlocker("CHILD_SENSOR", children,
                    "该测点是 " + children + " 个下级测点的父节点，删除会让能源树断链；"
                            + "请先调整下级测点的归属。"));
        }

        return List.copyOf(blockers);
    }
}
