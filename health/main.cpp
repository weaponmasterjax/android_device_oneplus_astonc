/*
 * Copyright (c) Qualcomm Technologies, Inc. and/or its subsidiaries.
 * SPDX-License-Identifier: BSD-3-Clause-Clear
 */

#define LOG_TAG "android.hardware.health-service.astonc"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include <array>
#include <memory>
#include <optional>
#include <string>
#include <string_view>

#include <android-base/file.h>
#include <android-base/logging.h>
#include <android-base/parseint.h>
#include <android-base/strings.h>
#include <android/binder_interface_utils.h>
#include <cutils/klog.h>
#include <cutils/properties.h>
#include <health-impl/Health.h>
#include <health/utils.h>

#ifndef CHARGER_FORCE_NO_UI
#define CHARGER_FORCE_NO_UI 0
#endif

#if !CHARGER_FORCE_NO_UI
#include <health-impl/ChargerUtils.h>
#endif

using aidl::android::hardware::health::HalHealthLoop;
using aidl::android::hardware::health::Health;
using aidl::android::hardware::health::HealthInfo;

#if !CHARGER_FORCE_NO_UI
using aidl::android::hardware::health::charger::ChargerCallback;
using aidl::android::hardware::health::charger::ChargerModeMain;

namespace aidl::android::hardware::health {
class ChargerCallbackImpl : public ChargerCallback {
  public:
    explicit ChargerCallbackImpl(const std::shared_ptr<Health>& service)
        : ChargerCallback(service) {}
    bool ChargerEnableSuspend() override { return true; }
};
}  // namespace aidl::android::hardware::health
#endif

namespace {

constexpr const char* gInstanceName = "default";
constexpr std::string_view gChargerArg{"--charger"};
constexpr const char* kPowerSupplySysfsPath = "/sys/class/power_supply";
constexpr int32_t kDefaultVbusVoltageUv = 5000000;
constexpr int kRetryCount = 100;

constexpr std::array<std::string_view, 3> kUcsiPsyNames = {
        "ucsi-source-psy-soc:qcom,pmic_glink:qcom,ucsi1",
        "ucsi-source-psy-soc:qcom,pmic_glink:qcom,ucsi2",
        "ucsi-source-psy-soc:pmic-glink:ucsi-glink1",
};

constexpr std::array<int, 7> kTargetNoPsy = {
        554,  // MSM_NEO_LA
        525,  // MSM_NEO_LE
        579,  // MSM_NEO_LA_V2
        673,  // MSM_SERAPH
        672,  // MSM_SERAPHP
        575,  // MSM_RB3_GEN2_SDM5430
        498,  // MSM_RB3_GEN2_SM6490
};

enum class PowerSupplyType {
    UNKNOWN = 0,
    AC,
    USB,
    WIRELESS,
    BATTERY,
    DOCK,
};

bool isIgnoredUcsiPsy(std::string_view name) {
    if (name.starts_with("ucsi-source-psy-")) {
        return true;
    }
    for (const auto ucsiName : kUcsiPsyNames) {
        if (name == ucsiName) {
            return true;
        }
    }
    return false;
}

std::optional<int32_t> tryReadInt(const std::string& path, int* errOut = nullptr) {
    std::string buf;
    if (!android::base::ReadFileToString(path, &buf)) {
        if (errOut != nullptr) {
            *errOut = errno;
        }
        return std::nullopt;
    }
    buf = android::base::Trim(buf);
    int32_t value = 0;
    if (!android::base::ParseInt(buf, &value)) {
        if (errOut != nullptr) {
            *errOut = EINVAL;
        }
        return std::nullopt;
    }
    if (errOut != nullptr) {
        *errOut = 0;
    }
    return value;
}

PowerSupplyType readPowerSupplyType(const std::string& path) {
    std::string buf;
    if (!android::base::ReadFileToString(path, &buf)) {
        return PowerSupplyType::UNKNOWN;
    }
    buf = android::base::Trim(buf);

    if (buf == "Battery") return PowerSupplyType::BATTERY;
    if (buf == "USB" || buf == "USB_PD_DRP") return PowerSupplyType::USB;
    if (buf == "Wireless") return PowerSupplyType::WIRELESS;
    if (buf == "Dock") return PowerSupplyType::DOCK;
    if (buf == "UPS" || buf == "Mains" || buf == "USB_DCP" || buf == "USB_HVDCP" ||
        buf == "USB_HVDCP_3" || buf == "USB_HVDCP_3P5" || buf == "USB_CDP" ||
        buf == "USB_ACA" || buf == "USB_C" || buf == "USB_PD" || buf == "DASH") {
        return PowerSupplyType::AC;
    }
    return PowerSupplyType::UNKNOWN;
}

class AstoncHealth : public Health {
  public:
    using Health::Health;

  protected:
    /**
     * Recompute online charger flags and max charging current/voltage while excluding
     * UCSI source power_supply entries that report port Rp capability (up to 3A/15W)
     * rather than negotiated charging limits.
     */
    void UpdateHealthInfo(HealthInfo* health_info) override {
        if (health_info == nullptr) {
            return;
        }

        std::unique_ptr<DIR, decltype(&closedir)> dir(opendir(kPowerSupplySysfsPath), closedir);
        if (!dir) {
            KLOG_WARNING(LOG_TAG, "Could not open %s\n", kPowerSupplySysfsPath);
            return;
        }

        health_info->chargerAcOnline = false;
        health_info->chargerUsbOnline = false;
        health_info->chargerWirelessOnline = false;
        health_info->chargerDockOnline = false;
        health_info->maxChargingCurrentMicroamps = 0;
        health_info->maxChargingVoltageMicrovolts = 0;

        double maxPower = 0.0;
        struct dirent* entry = nullptr;
        while ((entry = readdir(dir.get())) != nullptr) {
            const std::string_view name(entry->d_name);
            if (name == "." || name == ".." || isIgnoredUcsiPsy(name)) {
                continue;
            }

            const std::string psyDir = std::string(kPowerSupplySysfsPath) + "/" + std::string(name);
            PowerSupplyType type = readPowerSupplyType(psyDir + "/type");
            if (type == PowerSupplyType::BATTERY) {
                continue;
            }
            if (type == PowerSupplyType::UNKNOWN) {
                if (access((psyDir + "/is_dock").c_str(), R_OK) == 0) {
                    type = PowerSupplyType::DOCK;
                } else {
                    continue;
                }
            }

            const std::string onlinePath = psyDir + "/online";
            if (access(onlinePath.c_str(), R_OK) != 0) {
                continue;
            }
            if (tryReadInt(onlinePath).value_or(0) == 0) {
                continue;
            }

            switch (type) {
                case PowerSupplyType::AC:
                    health_info->chargerAcOnline = true;
                    break;
                case PowerSupplyType::USB:
                    health_info->chargerUsbOnline = true;
                    break;
                case PowerSupplyType::WIRELESS:
                    health_info->chargerWirelessOnline = true;
                    break;
                case PowerSupplyType::DOCK:
                    health_info->chargerDockOnline = true;
                    break;
                case PowerSupplyType::BATTERY:
                case PowerSupplyType::UNKNOWN:
                    break;
            }

            const int32_t chargingCurrent = tryReadInt(psyDir + "/current_max").value_or(0);

            int32_t chargingVoltage = 0;
            int err = 0;
            if (const auto vmax = tryReadInt(psyDir + "/voltage_max", &err); vmax.has_value()) {
                chargingVoltage = *vmax;
            } else if (err == ENOENT) {
                if (const auto vmaxDesign = tryReadInt(psyDir + "/voltage_max_design", &err);
                    vmaxDesign.has_value()) {
                    chargingVoltage = *vmaxDesign;
                } else if (err == ENOENT) {
                    chargingVoltage = kDefaultVbusVoltageUv;
                }
            }

            const double power = (static_cast<double>(chargingCurrent) / 1.0e6) *
                                 (static_cast<double>(chargingVoltage) / 1.0e6);
            if (maxPower < power) {
                health_info->maxChargingCurrentMicroamps = chargingCurrent;
                health_info->maxChargingVoltageMicrovolts = chargingVoltage;
                maxPower = power;
            }
        }
    }
};

void astonc_healthd_board_init(struct healthd_config* hc) {
    for (const auto ucsiName : kUcsiPsyNames) {
        hc->ignorePowerSupplyNames.push_back(android::String8(ucsiName.data(), ucsiName.size()));
    }

    const bool isNoBattPsy = property_get_bool("persist.vendor.hal_health.no_batt_psy", false);
    if (isNoBattPsy) {
        KLOG_INFO(LOG_TAG, "no support for batt_psy\n");
        return;
    }

    char socName[PROPERTY_VALUE_MAX] = {};
    property_get("ro.vendor.qti.soc_name", socName, "");
    if (strncmp(socName, "pikachu", PROPERTY_VALUE_MAX) == 0 ||
        strncmp(socName, "pikachup", PROPERTY_VALUE_MAX) == 0) {
        KLOG_INFO(LOG_TAG, "no support for batt_psy for pikachu/pikachup soc_name\n");
        return;
    }

    int soc = property_get_int32("ro.vendor.qti.soc_id", -1);
    if (soc <= 0) {
        FILE* fp = fopen("/sys/devices/soc0/soc_id", "r");
        if (fp != nullptr) {
            int parsedSoc = 0;
            if (fscanf(fp, "%d", &parsedSoc) == 1) {
                soc = parsedSoc;
            }
            fclose(fp);
        }
    }

    for (const int noPsySoc : kTargetNoPsy) {
        if (soc == noPsySoc) {
            KLOG_INFO(LOG_TAG, "no support for batt_psy with socid:%d\n", soc);
            return;
        }
    }

    int fd = -1;
    int retries = kRetryCount;
    while (retries > 0) {
        fd = open("/sys/class/power_supply/battery/capacity", O_RDONLY);
        if (fd >= 0) {
            KLOG_INFO(LOG_TAG, "opened battery/capacity after %d retries\n", kRetryCount - retries);
            int ret = 0;
            char buf = 0;
            while (retries > 0) {
                ret = read(fd, &buf, 1);
                if (ret >= 0) {
                    KLOG_INFO(LOG_TAG, "Read Batt Capacity after %d retries ret : %d\n",
                              kRetryCount - retries, ret);
                    close(fd);
                    return;
                }
                retries--;
                usleep(100000);
            }
            KLOG_ERROR(LOG_TAG, "Failed to read Battery Capacity ret=%d\n", ret);
            close(fd);
            return;
        }
        retries--;
        usleep(100000);
    }

    KLOG_ERROR(LOG_TAG, "Cannot open battery/capacity, fd=%d\n", fd);
}

}  // namespace

int main(int argc, char** argv) {
#ifdef __ANDROID_RECOVERY__
    android::base::InitLogging(argv, android::base::KernelLogger);
#endif
    auto config = std::make_unique<healthd_config>();
    ::android::hardware::health::InitHealthdConfig(config.get());
    astonc_healthd_board_init(config.get());
    auto binder = ndk::SharedRefBase::make<AstoncHealth>(gInstanceName, std::move(config));

    if (argc >= 2 && argv[1] == gChargerArg) {
#if !CHARGER_FORCE_NO_UI
        KLOG_INFO(LOG_TAG, "Starting charger mode with UI.");
        auto chargerCallback =
                std::make_shared<aidl::android::hardware::health::ChargerCallbackImpl>(binder);
        return ChargerModeMain(binder, chargerCallback);
#endif
        KLOG_INFO(LOG_TAG, "Starting charger mode without UI.");
    } else {
        KLOG_INFO(LOG_TAG, "Starting health HAL.");
    }

    auto halHealthLoop = std::make_shared<HalHealthLoop>(binder, binder);
    return halHealthLoop->StartLoop();
}
