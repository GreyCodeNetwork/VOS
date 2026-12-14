/*
 * NestBox Custom ROM Sensors AIDL HAL (android.hardware.sensors-service.nestbox)
 *
 * Replaces waydroid.stub_sensors_hal=1 with real host sensor passthrough or
 * simulated IMU/light/proximity data over NB_CH_SENSORS.
 */

#define LOG_TAG "nestbox-sensors-hal"

#include "../common/nb_hw_client.h"

#include <aidl/android/hardware/sensors/BnSensors.h>
#include <android/binder_manager.h>
#include <android/binder_process.h>
#include <log/log.h>

#include <string>
#include <vector>

namespace aidl::android::hardware::sensors {

class NestboxSensors : public BnSensors {
public:
    NestboxSensors() { client_.connect("sensors"); }

    ndk::ScopedAStatus getSensorsList(std::vector<SensorInfo>* out) override {
        out->clear();
        SensorInfo accel{};
        accel.sensorHandle = 1;
        accel.name = "NestBox Accelerometer";
        accel.vendor = "NestBox";
        accel.type = SensorType::ACCELEROMETER;
        accel.maxRange = 39.2266f;
        accel.resolution = 0.001f;
        accel.minDelayUs = 10000;
        out->push_back(accel);

        SensorInfo gyro{};
        gyro.sensorHandle = 2;
        gyro.name = "NestBox Gyroscope";
        gyro.vendor = "NestBox";
        gyro.type = SensorType::GYROSCOPE;
        gyro.maxRange = 34.9066f;
        gyro.resolution = 0.001f;
        gyro.minDelayUs = 10000;
        out->push_back(gyro);

        SensorInfo mag{};
        mag.sensorHandle = 3;
        mag.name = "NestBox Magnetometer";
        mag.vendor = "NestBox";
        mag.type = SensorType::MAGNETIC_FIELD;
        mag.maxRange = 4900.0f;
        mag.resolution = 0.1f;
        mag.minDelayUs = 20000;
        out->push_back(mag);
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus activate(int32_t handle, bool enabled) override {
        client_.send(NB_CH_SENSORS, NB_OP_SENS_ENABLE,
                     "{\"handle\":" + std::to_string(handle) +
                         ",\"enabled\":" + (enabled ? "true" : "false") + "}");
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus batch(int32_t handle, int64_t samplingPeriodNs, int64_t) override {
        const int hz = samplingPeriodNs > 0 ? static_cast<int>(1000000000LL / samplingPeriodNs) : 50;
        client_.send(NB_CH_SENSORS, NB_OP_SENS_ENABLE,
                     "{\"handle\":" + std::to_string(handle) + ",\"rateHz\":" + std::to_string(hz) + "}");
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus initialize(
        const ::aidl::android::hardware::common::fmq::MQDescriptor<Event, ::aidl::android::hardware::common::fmq::SynchronizedReadWrite>&,
        const ::aidl::android::hardware::common::fmq::MQDescriptor<int32_t, ::aidl::android::hardware::common::fmq::SynchronizedReadWrite>&,
        const std::shared_ptr<ISensorsCallback>&) override {
        return ndk::ScopedAStatus::ok();
    }

    ndk::ScopedAStatus flush(int32_t) override { return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus setOperationMode(OperationMode) override { return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus injectSensorData(const Event&) override { return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus registerDirectChannel(const SharedMemInfo&, int32_t*) override {
        return ndk::ScopedAStatus::fromServiceSpecificError(-ENOSYS);
    }
    ndk::ScopedAStatus unregisterDirectChannel(int32_t) override { return ndk::ScopedAStatus::ok(); }
    ndk::ScopedAStatus configDirectReport(int32_t, int32_t, RateLevel, int32_t*) override {
        return ndk::ScopedAStatus::fromServiceSpecificError(-ENOSYS);
    }

private:
    nestbox::hw::Client client_;
};

} // namespace aidl::android::hardware::sensors

int main() {
    ABinderProcess_setThreadPoolMaxThreadCount(2);
    auto sensors = ndk::SharedRefBase::make<aidl::android::hardware::sensors::NestboxSensors>();
    const std::string instance =
        std::string(aidl::android::hardware::sensors::NestboxSensors::descriptor) + "/default";
    binder_status_t st = AServiceManager_addService(sensors->asBinder().get(), instance.c_str());
    ALOGI("Registered %s: %d", instance.c_str(), st);
    ABinderProcess_joinThreadPool();
    return 1;
}
