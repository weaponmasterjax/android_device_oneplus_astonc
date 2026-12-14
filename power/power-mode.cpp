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
#include <cctype>
#include <cerrno>
#include <cstdlib>
#include <mutex>

namespace aidl {
namespace google {
namespace hardware {
namespace power {
namespace impl {
namespace pixel {

static constexpr int kDoubleTapGestureBit = 1 << 1;

using ::aidl::android::hardware::power::Mode;
using ::aidl::vendor::oplus::hardware::touch::IOplusTouch;

namespace {

std::mutex sTouchModeMutex;

bool parseHexMask(const std::string& raw, int* outMask) {
    const char* p = raw.c_str();
    while (*p != '\0' && std::isspace(static_cast<unsigned char>(*p))) {
        ++p;
    }
    if (*p == '\0' || *p == '+' || *p == '-') {
        return false;
    }
    errno = 0;
    char* end = nullptr;
    unsigned long parsed = std::strtoul(p, &end, 16);
    if (errno != 0 || end == p) {
        return false;
    }
    while (*end != '\0') {
        if (!std::isspace(static_cast<unsigned char>(*end))) {
            return false;
        }
        ++end;
    }
    *outMask = static_cast<int>(parsed);
    return true;
}

}  // namespace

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
            std::lock_guard<std::mutex> lock(sTouchModeMutex);
            const std::string instance = std::string() + IOplusTouch::descriptor + "/default";
            std::shared_ptr<IOplusTouch> touchService = IOplusTouch::fromBinder(
                ndk::SpAIBinder(AServiceManager_waitForService(instance.c_str())));
            if (!touchService) {
                LOG(ERROR) << "Failed to acquire IOplusTouch service for " << toString(type);
                return false;
            }
            LOG(INFO) << "Power mode: " << toString(type) << " isDoubleTapEnabled: " << enabled;

            std::string tmp;
            auto readStatus = touchService->touchReadNodeFile(0, 21, &tmp);
            int currentMask = 0;
            if (!readStatus.isOk() || !parseHexMask(tmp, &currentMask)) {
                LOG(ERROR) << "Failed to read/parse node 21 (ok=" << readStatus.isOk()
                           << ", raw='" << tmp << "'); refusing to overwrite gesture mask";
                return false;
            }

            int newMask = enabled ? (currentMask | kDoubleTapGestureBit)
                                  : (currentMask & ~kDoubleTapGestureBit);
            if (newMask == currentMask) {
                LOG(DEBUG) << "Power-Touch double_tap_enable_indep unchanged mask=" << newMask;
                return true;
            }

            int res1 = 0;
            int res2 = 0;
            ndk::ScopedAStatus writeStatus1;
            ndk::ScopedAStatus writeStatus2;
            if (newMask != 0) {
                writeStatus1 = touchService->touchWriteNodeFile(0, 1, "1", &res1);
                writeStatus2 =
                    touchService->touchWriteNodeFile(0, 21, std::to_string(newMask), &res2);
            } else {
                writeStatus1 = touchService->touchWriteNodeFile(0, 21, "0", &res1);
                writeStatus2 = touchService->touchWriteNodeFile(0, 1, "0", &res2);
            }
            if (!writeStatus1.isOk() || !writeStatus2.isOk() || res1 < 0 || res2 < 0) {
                LOG(ERROR) << "Power-Touch write failed mask=" << newMask
                           << " status1=" << writeStatus1.getDescription() << " res1=" << res1
                           << " status2=" << writeStatus2.getDescription() << " res2=" << res2;
                return false;
            }
            LOG(DEBUG) << "Power-Touch write double_tap_enable_indep mask=" << newMask
                       << " res1=" << res1 << " res2=" << res2;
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
