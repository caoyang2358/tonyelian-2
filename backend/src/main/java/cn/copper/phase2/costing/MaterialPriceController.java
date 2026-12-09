package cn.copper.phase2.costing;

import cn.copper.phase2.common.ApiResponse;
import cn.copper.phase2.costing.MaterialPriceModels.PricePage;
import cn.copper.phase2.costing.MaterialPriceModels.PriceWriteResult;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 物料单价接口。
 *
 * <p>单独占 {@code /costing/material-prices} 子路径，不并进库存成本那几个端点：
 * 价格是人工维护的输入，库存成本是投影出来的结果，两者的写入权限与审计要求不同。</p>
 *
 * <p>不提供删除。价格是估值依据，删掉一条会让引用它的历史估值无法解释；
 * 录错了走更正，录重了会被同日唯一键挡住。</p>
 */
@RestController
@RequestMapping("/api/v1/costing/material-prices")
public class MaterialPriceController {

    private final MaterialPriceService service;

    public MaterialPriceController(MaterialPriceService service) {
        this.service = service;
    }

    /** 价格列表，同时给出当日各件物料实际采用的价（各用各的价，无回落）。 */
    @GetMapping
    public ApiResponse<PricePage> prices(
            @RequestParam(required = false) String materialType,
            @RequestParam(required = false) Long materialId,
            @RequestParam(required = false) Boolean includeHistory,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return ApiResponse.success(service.search(materialType, materialId, includeHistory, page, pageSize));
    }

    /**
     * 登记一条生效价。同日同物料已有价时以新录的为准（旧行自动失效），不再报冲突。
     *
     * <p>2026-12-03：同日重复由「拒绝并提示去更正」改为「覆盖」。同日唯一键含
     * {@code current_marker}，停用旧行后插入新行即可，无需改表。</p>
     */
    @PostMapping
    public ApiResponse<PriceWriteResult> create(@RequestBody JsonNode body) {
        return ApiResponse.success(service.create(body));
    }

    /**
     * 「更正原价」已于 2026-12-03 停用，接口撤下。
     *
     * <p>与能源价格那次同一决定，但理由不同：物料价只用于估值（两列估算），
     * <strong>不参与核算</strong>，没有「改了价却改不了已算好的账」的矛盾。
     * 那为什么还是撤？因为这一列回答的是「仓库里的货现在值多少」，不是「历史上某天值多少」——
     * 要调价就登记新的生效日，录错了就同日重录覆盖。<strong>更正只服务「改一条还没生效的
     * 录入错误」，而这件事重录一遍就解决了</strong>，留一个要选原价、填原因、再确认的入口，
     * 多出来的只有操作步骤。</p>
     *
     * <p>服务层的 {@code correct} 保留未删：历史数据里若有更正痕迹仍要能读出。</p>
     */
}
