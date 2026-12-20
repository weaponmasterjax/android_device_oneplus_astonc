/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

#define LOG_TAG "vendor.oplus.hardware.displaypanelfeature-service"

#include <aidl/vendor/oplus/hardware/displaypanelfeature/BnDisplayPanelFeature.h>
#include <android-base/logging.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>

#include <cstdint>
#include <string>
#include <vector>

namespace aidl::vendor::oplus::hardware::displaypanelfeature {
namespace {

constexpr int32_t kPanelInfoFeature = 9;
constexpr int32_t kMainPanelStageFeature = 0x22;
constexpr int32_t kDefaultPanelStage = 4;

class DisplayPanelFeature final : public BnDisplayPanelFeature {
  public:
    ndk::ScopedAStatus getDisplayPanelFeatureValue(int32_t featureId,
                                                   std::vector<int32_t>* featureValues,
                                                   int32_t* _aidl_return) override {
        if (featureId == kMainPanelStageFeature) {
            *featureValues = {kDefaultPanelStage};
            *_aidl_return = 0;
        } else {
            featureValues->clear();
            *_aidl_return = -1;
        }
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus setDisplayPanelFeatureValue(int32_t /*featureId*/,
                                                   const std::vector<int32_t>& /*featureValues*/,
                                                   int32_t* _aidl_return) override {
        *_aidl_return = 0;
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus getDisplayPanelInfo(int32_t featureId,
                                           std::vector<std::string>* panelInfo,
                                           int32_t* _aidl_return) override {
        if (featureId == kPanelInfoFeature) {
            // FusionLightUtils::GetPanelId() parses "P_3" to panel_id 1 (BOE).
            *panelInfo = {"0", "P_3"};
            *_aidl_return = 0;
        } else {
            panelInfo->clear();
            *_aidl_return = -1;
        }
        return ndk::ScopedAStatus::ok();
    }
};

}  // namespace
}  // namespace aidl::vendor::oplus::hardware::displaypanelfeature

int main() {
    using aidl::vendor::oplus::hardware::displaypanelfeature::DisplayPanelFeature;
    using aidl::vendor::oplus::hardware::displaypanelfeature::IDisplayPanelFeature;

    ABinderProcess_setThreadPoolMaxThreadCount(0);
    std::shared_ptr<DisplayPanelFeature> service = ndk::SharedRefBase::make<DisplayPanelFeature>();

    const std::string instance = std::string(IDisplayPanelFeature::descriptor) + "/default";
    binder_status_t status =
            AServiceManager_addService(service->asBinder().get(), instance.c_str());
    if (status != STATUS_OK) {
        LOG(FATAL) << "Failed to register " << instance << ": " << status;
    }

    LOG(INFO) << "Registered " << instance;
    ABinderProcess_joinThreadPool();
    return EXIT_FAILURE;  // should not reach
}
