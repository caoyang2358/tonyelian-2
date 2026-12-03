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
 * 铜原材料单价接口。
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

    /** 价格列表，同时给出当日各含铜物料实际采用的价（含回落关系）。 */
    @GetMapping
    public ApiResponse<PricePage> prices(
            @RequestParam(required = false) String materialType,
            @RequestParam(required = false) Boolean includeHistory,
            @RequestParam(required = false) Integer page,
            @RequestParam(required = false) Integer pageSize) {
        return ApiResponse.success(service.search(materialType, includeHistory, page, pageSize));
    }

    /** 新增一条生效价。同日同物料已有价时不予覆盖，提示改用更正。 */
    @PostMapping
    public ApiResponse<PriceWriteResult> create(@RequestBody JsonNode body) {
        return ApiResponse.success(service.create(body));
    }

    /** 更正原价：原行保留并退出当前有效集合，新行承接后续估值。 */
    @PostMapping("/{priceId}/corrections")
    public ApiResponse<PriceWriteResult> correct(@PathVariable String priceId,
                                                 @RequestBody JsonNode body) {
        return ApiResponse.success(service.correct(priceId, body));
    }
}
