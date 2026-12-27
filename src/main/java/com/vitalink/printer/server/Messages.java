package com.vitalink.printer.server;

import net.minecraft.server.level.ServerPlayer;

/** Localize server feedback once per transition. Coordinates and registry identifiers stay intact. */
final class Messages {
    private Messages() {}
    static String forPlayer(ServerPlayer player, String text) {
        if(text==null || text.isEmpty() || player.getLanguage().startsWith("zh")) return text;
        int separator=text.indexOf(' ');
        String key=separator<0?text:text.substring(0,separator);
        String translated=switch(key){
            case "按住右键并瞄准投影继续" -> "Aim and hold Use to resume";
            case "不兼容的建筑结构" -> "Unsupported structure";
            case "不可分割的结构超过每刻施工预算" -> "One assembly exceeds the per-tick budget";
            case "不支持工具损耗或不明材料" -> "Unsupported tool wear or unknown material";
            case "材料不足，补齐后重新确认" -> "Restock missing materials and confirm again";
            case "正在取消打印" -> "Cancelling print";
            case "正在撤回" -> "Undoing print";
            case "正在施工" -> "Building";
            case "准备打印" -> "Materials paid. Ready to print";
            case "打印已暂停" -> "Printing paused";
            case "部署者暂时离线或不在当前维度" -> "Owner offline or in another dimension";
            case LocalReceipts.WAITING -> "Checking this payment. Re-equip the original backpack or reconnect its network";
            case "正在核对已放置的方块" -> "Checking the saved building";
            case "现场已保留，可续打或撤回" -> "Site preserved. Resume or undo";
            case "正在续建" -> "Resuming construction";
            case "仍有材料缺口，补齐后续打" -> "Restock missing materials before resuming";
            case "请手持打印枪重新确认" -> "Hold the printer and confirm again";
            case "打印设备已切换" -> "Equipped printer changed";
            case "材料来源已变化，请重新确认" -> "Material source changed. Confirm again";
            case "相同位置已有这份蓝图的工程" -> "This blueprint already has a job here";
            case "该笔打印已结束" -> "This order has ended";
            case "蓝图正在传输或请求过快，请稍后重试" -> "Upload in progress or too many requests. Try again shortly";
            case "蓝图上传失败，请稍后重试" -> "Upload failed. Try again shortly";
            case "蓝图上传超时，请重新确认" -> "Upload timed out. Confirm again";
            case "旧的上传已被新请求取代" -> "New request replaced the pending upload";
            case "部分设置未还原，请查看明细" -> "Check settings that could not be restored";
            case "检测到已退还的材料，可安全撤回剩余工程" -> "Refund detected. Undo the remaining work";
            case "维度网络响应异常，正在复查本笔材料" -> "Checking this transfer after a network storage error";
            case "材料种类超限" -> "Too many material types";
            case "拆除受保护" -> "Protected against removal";
            case "超出范围或无权限" -> "Out of range or access denied";
            case "传送带起点重复" -> "Duplicate belt start";
            case "床的方向或部件不完整" -> "Invalid bed orientation or missing part";
            case "创造建筑无材料返还" -> "No refunds for creative prints";
            case "等待当前施工任务结束" -> "Wait for the current build to finish";
            case "等待区块加载" -> "Waiting for chunk";
            case "正在复核已落地的方块" -> "Verifying placed blocks";
            case "施工期间方块发生变化" -> "Block changed during construction";
            case "等待施工" -> "Queued";
            case "等待玩家返回" -> "Waiting for owner";
            case "等待玩家或生物离开" -> "Waiting for players or mobs to move";
            case "服务器施工容量已满" -> "Server construction limit reached";
            case "建筑记录需要复核" -> "Building needs review";
            case "结构缺少主体或存在孤立部件" -> "Incomplete assembly";
            case "空间不足或目标不可用" -> "No space or unavailable destination";
            case "库存已改变，请重新选择" -> "Storage changed. Select again";
            case "蓝图包含重复坐标" -> "Duplicate positions";
            case "蓝图超出当前等级的规模限制" -> "Too large for this printer";
            case "没有施工权限" -> "Build permission denied";
            case "瞄准投影并按住右键" -> "Aim and hold Use to print";
            case "目标区域受保护" -> "Protected area";
            case "目标位置已占用" -> "Occupied position";
            case "请清空容器、流体或传送带" -> "Empty containers, fluids or belts";
            case "请先清理已满的回收仓" -> "Clear some space in recovery storage first";
            case "请重新瞄准并检查建筑" -> "Aim at the building and inspect it again";
            case "任务已结束" -> "Job ended";
            case "施工受保护" -> "Protected against placement";
            case "施工受阻" -> "Construction blocked";
            case "双层结构不完整" -> "Incomplete tall block";
            case "维度网络不可用" -> "Dimension network unavailable";
            case "未送达材料已进入个人回收仓" -> "Remaining items moved to recovery storage";
            case "位置超出世界边界" -> "Outside the world border";
            case "无法部署" -> "Placement failed";
            case "无法核算所需材料" -> "Unknown requirements";
            case "无可验证材料" -> "Cannot verify cost";
            case "已达到当前等级任务上限" -> "Printer job limit reached";
            case "已登记建筑" -> "Registered building";
            case "已转出" -> "Transferred";
            case "暂不支持的方块" -> "Unsupported block";
            case "正在拆除" -> "Recycling";
            case "正在打印" -> "Printing";
            case "正在提交" -> "Building";
            case "正在校验" -> "Validating";
            case "只支持完整、未包壳且长度合规的传送带" -> "Requires an intact uncased belt of permitted length";
            default -> key;
        };
        return separator<0?translated:translated+text.substring(separator);
    }
}
