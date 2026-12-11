/*
 * Copyright (C) 2024 The LineageOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#include <aidl/android/hardware/power/BnPower.h>
#include <aidl/vendor/oplus/hardware/touch/IOplusTouch.h>
#include <android-base/file.h>
#include <android-base/logging.h>
#include <linux/input.h>
#include <android/binder_manager.h>
#include <cstdlib>

namespace aidl {
namespace google {
namespace hardware {
namespace power {
namespace impl {
namespace pixel {

static constexpr int kDoubleTapGestureBit = 1 << 1;

using ::aidl::android::hardware::power::Mode;

using ::aidl::vendor::oplus::hardware::touch::IOplusTouch;
std::shared_ptr<IOplusTouch> mTouchService;

bool isDeviceSpecificModeSupported(Mode type, bool* _aidl_return) {
    switch (type) {
        case Mode::DOUBLE_TAP_TO_WAKE:
            *_aidl_return = true;
            return true;
        default:
            return false;
    }
}

bool setDeviceSpecificMode(Mode type, bool enabled) {
    switch (type) {
        case Mode::DOUBLE_TAP_TO_WAKE: {
            const std::string instance = std::string() + IOplusTouch::descriptor + "/default";
            mTouchService = IOplusTouch::fromBinder(
                ndk::SpAIBinder(AServiceManager_waitForService(instance.c_str())));
            if (!mTouchService) {
                LOG(ERROR) << "Failed to acquire IOplusTouch service for " << toString(type);
                return false;
            }
            LOG(INFO) << "Power mode: " << toString(type) << " isDoubleTapEnabled: " << enabled;

            std::string tmp;
            int mask = 0;
            auto readStatus = mTouchService->touchReadNodeFile(0, 21, &tmp);
            if (readStatus.isOk() && !tmp.empty()) {
                char* end = nullptr;
                long parsed = std::strtol(tmp.c_str(), &end, 16);
                if (end != tmp.c_str()) {
                    mask = static_cast<int>(parsed);
                }
            }

            if (enabled) {
                mask |= kDoubleTapGestureBit;
            } else {
                mask &= ~kDoubleTapGestureBit;
            }

            int result = 0;
            if (mask != 0) {
                mTouchService->touchWriteNodeFile(0, 1, "1", &result);
                mTouchService->touchWriteNodeFile(0, 21, std::to_string(mask), &result);
            } else {
                mTouchService->touchWriteNodeFile(0, 21, "0", &result);
                mTouchService->touchWriteNodeFile(0, 1, "0", &result);
            }
            LOG(DEBUG) << "Power-Touch write double_tap_enable_indep mask=" << mask
                       << " result=" << result;
            return true;
        }
        default:
            return false;
    }
}

}  // namespace pixel 
}  // namespace impl
}  // namespace power
}  // namespace hardware
}  // namespace google
}  // namespace aidl
