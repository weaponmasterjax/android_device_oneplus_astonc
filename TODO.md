# `astonc` FusionLight 接入 TODO 与排查报告

## 目标与硬件信息

- **机型 / Project**：`astonc`（`23801`）
- **显示面板**：`AA551_P_3_A0004_dsc_cmd`（`oplus,mdss-dsi-manufacture = "P_3"` → `panel_id = 1`）
- **光感芯片**：`tcs3720`（`module_id = 3`）
- **后端 Sensors SubHAL**：`sensors.ssc.so`
- **约束**：不改动 `hardware/oplus` 仓库

---

## 一、缺失的原厂 Blob（待从 `astonc` 原厂 `odm` 提取并加入 `proprietary-files.txt`）

- [ ] **【必需】FusionLight 算法配置文件**
  - **路径**：`odm/etc/fusionlight_profile/`（对应本机应包含 `fusionlight_Main_1_3.json` 及/或 `fusionlight_Main_1_3_<0..4>.json`）
  - **影响**：`FusionLightUtils::LoadConfig()` 查找不到 profile 时直接失败，`sensors.fusionlight.so` 会降级为透传未补偿的原始 lux。

- [ ] **【必需】`IDisplayPanelFeature` AIDL 服务**
  - **路径**：
    - `odm/bin/hw/vendor.oplus.hardware.displaypanelfeature-service`
    - 对应的 init `.rc`（如 `odm/etc/init/vendor.oplus.hardware.displaypanelfeature-service.rc`）
    - 对应的 VINTF manifest `.xml`
    - 该服务依赖的 `odm/lib64/*.so`
  - **影响**：`FusionLightUtils::GetMainPanelConfig()` 需要访问 `vendor.oplus.hardware.displaypanelfeature.IDisplayPanelFeature/default` 获取面板名称（feature `9`）与阶段（feature `0x22`）；缺失时 `LoadConfig()` 直接中止。

- [ ] **【建议】`ISensorFeature` AIDL V1 服务（读取单机出厂漏光校准数据）**
  - **路径**：
    - `odm/bin/hw/vendor-oplus-hardware-oplusSensor-V1-service`
    - 对应的 init `.rc`
    - 对应的 VINTF manifest `.xml`
    - 该服务依赖的 `odm/lib64/*.so`
  - **说明**：`hardware/oplus/sensors/fusionlight` 仅通过 AIDL 接口 `vendor.oplus.hardware.oplusSensor.ISensorFeature/default::getSensorCalibrationData(33171070)` 读取单机产线漏光校准值（`R_VIEW_*_MAX` ~ `W_VIEW_*_MAX_M`），不使用 HIDL `@1.0`。缺失时 FusionLight 仍可运行，但会回退到 `1.0` 默认单位校准系数。

- [ ] **【按需】CWB 加权采样表**
  - **路径**：`odm/etc/display/cwb_weightspos.json`
  - **说明**：仅当 `fusionlight_Main_1_3*.json` 中 `SupportCWBScreenshotWeighted` 为 `true` 时使用；缺失时自动回退到 3×3 步长无权重采样。

---

## 二、待恢复的设备树与 Display HAL 修改（补齐 Blob 后执行）

- [ ] 新增 `device/oneplus/astonc/configs/sensors/hals.conf`
  - 将 `sensors.ssc.so` 替换为 `sensors.fusionlight.so`，保留 `sensors.dynamic_sensor_hal.so` 与 `sensors.oplus.so`：
    ```text
    sensors.dynamic_sensor_hal.so
    sensors.fusionlight.so
    sensors.oplus.so
    ```

- [ ] 修改 `device/oneplus/astonc/device.mk`
  - 在 `PRODUCT_PACKAGES` 中添加 `sensors.fusionlight`。
  - 在 `inherit-product device/oneplus/sm8550-common/common.mk` 之前通过 `PRODUCT_COPY_FILES` 覆盖拷贝 `$(LOCAL_PATH)/configs/sensors/hals.conf:$(TARGET_COPY_OUT_VENDOR)/etc/sensors/hals.conf`。
  - 设置 Soong 变量：`$(call soong_config_set,OPLUS_SENSORS_FUSIONLIGHT,BACKEND_SUBHAL_LIB_NAME,sensors.ssc.so)`。

- [ ] 修改 `device/oneplus/astonc/properties/vendor.prop`
  - 添加：`ro.vendor.oplus.sensor.high_pwm_rgb=true`

- [ ] 修复 `hardware/qcom-caf/sm8550/display/composer/` 的 AIDL CWB 回调 Bug
  - **涉及文件**：`hwc_session.h`、`hwc_session_services.cpp`、`DisplayConfigAIDL.cpp`
  - **问题根因**：`DisplayConfigAIDL::setCWBOutputBuffer` 当前错误地校验并传入未初始化的 HIDL 成员 `callback_`，导致 `CwbSampler` 通过 `vendor.qti.hardware.display.config.IDisplayConfig/default` 发起的每次 CWB 截屏请求都会立即失败（`EX_ILLEGAL_ARGUMENT`），且完成回调无法送达。
  - **修复方案**：保留原有 HIDL `DisplayConfig::ConfigCallback` 路径，参照 `hardware/qcom-caf/sm8650/display/composer/` 为 `HWCSession::CWB` 与 `QueueNode` 补全 `std::shared_ptr<IDisplayConfigCallback>` 路径，并在 `NotifyCWBStatus` 中调用 `aidl_callback->notifyCWBBufferDone(status, ::android::dupToAidl(cwb_node->buffer))`。

---

## 三、已确认就绪的组件（IDA Pro 与代码核验结论）

- **`vendor/lib64/sensors.ssc.so`**（IDA Pro 核验）
  - 当 `ro.vendor.oplus.sensor.high_pwm_rgb=true` 时会自动停用 `oplus_ambient_light`（type `5`）并注册 `oplus_high_pwm_light`（type `33171070`，`qti.sensor.high_pwm_rgb`）。
  - `oplus_high_pwm_light::handle_oplus_wise_rgb_event` 写入 `Event::u.data` 的字段布局（`[0]` raw lux、`[2]` pwm/dc flags、`[3]` brightness、`[4..7]` RGBC）与 `hardware/oplus/sensors/fusionlight/FusionLightProcessor.cpp` 完全一致。
  - `ro.vendor.oplus.sensor.brl_receive` 默认为 `true`，会自动打开 `/dev/ssc_interactive` 同步屏幕亮度与空白状态。

- **`odm/etc/sensor/sensor_config.json` 与 `aston-sensor-23801.dtsi`**
  - 已包含 `tcs3720` 配置、`R_VIEW_*_MAX` ~ `W_VIEW_*_MAX_M` 字段以及内核 `ssc_interactive`（`need_lb_algo = <1>`）节点。

- **`hardware/oplus`**
  - `sensors/fusionlight` 模块（含 pre-V2.1 view 模型支持）、SEPolicy（`hal_sensors_default.te`、`hal_oplus_displaypanelfeature_aidl.te`、`hal_oplus_sensor_aidl.te`、`property_contexts`、`service_contexts`、`file_contexts`）与 `vintf/device_framework_matrix.xml` 均已就绪，无需改动。
