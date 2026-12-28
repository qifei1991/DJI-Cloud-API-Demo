package com.dji.sample.manage.service.impl;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.bean.copier.CopyOptions;
import com.dji.sample.cloudapi.client.DeviceClient;
import com.dji.sample.component.websocket.model.BizCodeEnum;
import com.dji.sample.manage.model.dto.DeviceDTO;
import com.dji.sample.manage.model.dto.DevicePayloadReceiver;
import com.dji.sample.manage.model.dto.DockSetDTO;
import com.dji.sample.manage.model.enums.DeviceFirmwareStatusEnum;
import com.dji.sample.manage.model.param.DeviceQueryParam;
import com.dji.sample.manage.service.IDeviceDictionaryService;
import com.dji.sample.manage.service.IDevicePayloadService;
import com.dji.sample.manage.service.IDeviceRedisService;
import com.dji.sample.manage.service.IDeviceService;
import com.dji.sample.manage.service.IDockSetService;
import com.dji.sdk.cloudapi.device.*;
import com.dji.sdk.cloudapi.device.api.AbstractDeviceService;
import com.dji.sdk.cloudapi.property.DistanceLimitStatusData;
import com.dji.sdk.cloudapi.property.DistanceLimitStatusSet;
import com.dji.sdk.cloudapi.property.DockDroneCommanderFlightHeight;
import com.dji.sdk.cloudapi.property.DockDroneCommanderModeLostAction;
import com.dji.sdk.cloudapi.property.DockDroneRthMode;
import com.dji.sdk.cloudapi.property.HeightLimitSet;
import com.dji.sdk.cloudapi.property.PropertySetEnum;
import com.dji.sdk.cloudapi.property.api.AbstractPropertyService;
import com.dji.sdk.cloudapi.tsa.DeviceIconUrl;
import com.dji.sdk.cloudapi.tsa.IconUrlEnum;
import com.dji.sdk.common.SDKManager;
import com.dji.sdk.config.version.GatewayManager;
import com.dji.sdk.mqtt.MqttReply;
import com.dji.sdk.mqtt.osd.TopicOsdRequest;
import com.dji.sdk.mqtt.property.PropertySetReplyResultEnum;
import com.dji.sdk.mqtt.state.TopicStateRequest;
import com.dji.sdk.mqtt.state.TopicStateResponse;
import com.dji.sdk.mqtt.status.TopicStatusRequest;
import com.dji.sdk.mqtt.status.TopicStatusResponse;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.messaging.MessageHeaders;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

/**
 * @author sean
 * @version 1.7
 * @date 2023/7/4
 */
@Service
@Slf4j
public class SDKDeviceService extends AbstractDeviceService {

    @Autowired
    private IDeviceRedisService deviceRedisService;

    @Autowired
    private IDeviceService deviceService;

    @Autowired
    private IDeviceDictionaryService dictionaryService;

    @Autowired
    private IDevicePayloadService devicePayloadService;

    @Autowired
    private DeviceClient deviceClient;

    @Autowired
    private IDockSetService dockSetService;

    @Autowired
    private AbstractPropertyService abstractPropertyService;

    @Autowired
    @Qualifier("asyncThreadPool")
    private Executor asyncThreadPool;

    /**
     * 已上线但尚未按机场设置同步限高限远的飞行器
     */
    private final Set<String> pendingLimitSync = ConcurrentHashMap.newKeySet();

    @Override
    public TopicStatusResponse<MqttReply> updateTopoOnline(TopicStatusRequest<UpdateTopo> request, MessageHeaders headers) {
        UpdateTopo updateTopo = request.getData();
        UpdateTopoSubDevice updateTopoSubDevice = updateTopo.getSubDevices().get(0);
        String deviceSn = updateTopoSubDevice.getSn();
        log.info("- [设备上线]上线设备SN，网关SN: {}, 飞行器SN: {}", request.getFrom(), deviceSn);

        Optional<DeviceDTO> deviceOpt = deviceRedisService.getDeviceOnline(deviceSn);
        Optional<DeviceDTO> gatewayOpt = deviceRedisService.getDeviceOnline(request.getFrom());
        log.info("- [设备上线]判断设备是否在线，dock: {}, subDevice: {}.", gatewayOpt.isPresent(), deviceOpt.isPresent());

        GatewayManager gatewayManager = SDKManager.registerDevice(request.getFrom(), deviceSn,
                updateTopo.getDomain(), updateTopo.getType(), updateTopo.getSubType(), updateTopo.getThingVersion(),
                updateTopoSubDevice.getThingVersion());

        // 设备都在线的情况下更新设备上线状态和时间
        if (deviceOpt.isPresent() && gatewayOpt.isPresent()) {
            deviceOnlineAgain(deviceOpt.get().getWorkspaceId(), request.getFrom(), deviceSn);
            pendingLimitSync.add(deviceSn);
            return new TopicStatusResponse<MqttReply>().setData(MqttReply.success());
        }

        // 更新绑定飞机的所有网关信息，避免飞机在别的机场绑定过
        changeSubDeviceParent(deviceSn, request.getFrom());

        DeviceDTO gateway = deviceGatewayConvertToDevice(request.getFrom(), updateTopo);
        Optional<DeviceDTO> gatewayEntityOpt = onlineSaveDevice(gateway, deviceSn, null);
        log.info("- [设备上线]保存机场设备信息，{}.", gatewayEntityOpt);
        if (gatewayEntityOpt.isEmpty()) {
            log.error("Failed to go online, please check the status data or code logic.");
            return null;
        }
        DeviceDTO subDevice = subDeviceConvertToDevice(updateTopoSubDevice);
        if (!StringUtils.hasText(subDevice.getOrganizationId())) {
            subDevice.setOrganizationId(gateway.getOrganizationId());
        }
        // 如果机场是在飞机未开机状态下绑定的，飞机上线的时候需要设置绑定的组织ID
        Optional<DeviceDTO> subDeviceEntityOpt = onlineSaveDevice(subDevice, null, gateway.getDeviceSn());
        log.info("- [设备上线]保存飞行器设备信息，{}.", subDeviceEntityOpt);
        if (subDeviceEntityOpt.isEmpty()) {
            log.error("Failed to go online, please check the status data or code logic.");
            return null;
        }
        subDevice = subDeviceEntityOpt.get();
        gateway = gatewayEntityOpt.get();
        dockGoOnline(gateway, subDevice);
        deviceService.gatewayOnlineSubscribeTopic(gatewayManager);

        if (!StringUtils.hasText(subDevice.getWorkspaceId())) {
            return new TopicStatusResponse<MqttReply>().setData(MqttReply.success());
        }

        // Subscribe to topic related to drone devices.
        deviceService.subDeviceOnlineSubscribeTopic(gatewayManager);
        deviceService.pushDeviceOnlineTopo(gateway.getWorkspaceId(), gateway.getDeviceSn(), subDevice.getDeviceSn());
        log.info("Drone {} online.", subDevice.getDeviceSn());
        pendingLimitSync.add(subDevice.getDeviceSn());

        // add by Qfei, report device online.
        try {
            this.deviceClient.reportOnline(deviceService.getDeviceBySn(gateway.getDeviceSn()));
            this.deviceClient.reportOnline(deviceService.getDeviceBySn(subDevice.getDeviceSn()));
        } catch (Exception e) {
            log.error("上报失败");
        }
        return new TopicStatusResponse<MqttReply>().setData(MqttReply.success());
    }

    @Override
    public TopicStatusResponse<MqttReply> updateTopoOffline(TopicStatusRequest<UpdateTopo> request, MessageHeaders headers) {
        GatewayManager gatewayManager = SDKManager.registerDevice(request.getFrom(), null,
                request.getData().getDomain(), request.getData().getType(),
                request.getData().getSubType(), request.getData().getThingVersion(), null);
        deviceService.gatewayOnlineSubscribeTopic(gatewayManager);
        // Only the remote controller is logged in and the aircraft is not connected.
        Optional<DeviceDTO> deviceOpt = deviceRedisService.getDeviceOnline(request.getFrom());
        if (deviceOpt.isEmpty()) {
            // When connecting for the first time
            DeviceDTO gatewayDevice = deviceGatewayConvertToDevice(request.getFrom(), request.getData());
            Optional<DeviceDTO> gatewayDeviceOpt = onlineSaveDevice(gatewayDevice, null, null);
            if (gatewayDeviceOpt.isEmpty()) {
                return null;
            }
            deviceService.pushDeviceOnlineTopo(gatewayDeviceOpt.get().getWorkspaceId(), request.getFrom(), null);
            return new TopicStatusResponse<MqttReply>().setData(MqttReply.success());
        }

        String deviceSn = deviceOpt.get().getChildDeviceSn();
        if (!StringUtils.hasText(deviceSn)) {
            return new TopicStatusResponse<MqttReply>().setData(MqttReply.success());
        }

        deviceService.subDeviceOffline(deviceSn);
        return new TopicStatusResponse<MqttReply>().setData(MqttReply.success());
    }

    @Override
    public void osdDock(TopicOsdRequest<OsdDock> request, MessageHeaders headers) {
        String from = request.getFrom();
        Optional<DeviceDTO> deviceOpt = deviceRedisService.getDeviceOnline(from);
        if (deviceOpt.isEmpty() || !StringUtils.hasText(deviceOpt.get().getWorkspaceId())) {
            deviceOpt = deviceService.getDeviceBySn(from);
            if (deviceOpt.isEmpty()) {
                log.error("Please restart the Dock.");
                return;
            }
        }

        DeviceDTO device = deviceOpt.get();
        if (!StringUtils.hasText(device.getWorkspaceId())) {
            log.error("Please bind the dock first.");
        }
        if (StringUtils.hasText(device.getChildDeviceSn())) {
            deviceService.getDeviceBySn(device.getChildDeviceSn()).ifPresent(device::setChildren);
        }

        deviceRedisService.setDeviceOnline(device);
        fillDockOsd(from, request.getData());

        deviceService.pushOsdDataToWeb(device.getWorkspaceId(), BizCodeEnum.DOCK_OSD, from, request.getData());

        // Dock osd report.
        this.deviceClient.reportDockOsdInfo(request.getData(), from);
    }

    @Override
    public void osdDockDrone(TopicOsdRequest<OsdDockDrone> request, MessageHeaders headers) {
        String from = request.getFrom();
        Optional<DeviceDTO> deviceOpt = deviceRedisService.getDeviceOnline(from);
        if (deviceOpt.isEmpty()) {
            deviceOpt = deviceService.getDeviceBySn(from);
            if (deviceOpt.isEmpty()) {
                log.error("Please restart the drone.");
                return;
            }
        }

        if (!StringUtils.hasText(deviceOpt.get().getWorkspaceId())) {
            log.error("Please restart the drone.");
        }

        DeviceDTO device = deviceOpt.get();
        boolean firstOsdAfterOnline = deviceRedisService.getDeviceOsd(from, OsdDockDrone.class).isEmpty();
        boolean waitLimitSync = pendingLimitSync.remove(from);
        device.setStatus(true);
        deviceRedisService.setDeviceOnline(device);
        deviceRedisService.setDeviceOsd(from, request.getData());
        log.debug("Drone mode, code: {}, Tid: {}", request.getData().getModeCode(), request.getTid());

        deviceService.pushOsdDataToWeb(device.getWorkspaceId(), BizCodeEnum.DEVICE_OSD, from, request.getData());

        // Report drone osd status.
        this.deviceClient.reportDockDroneOsdInfo(request.getData(), device.getDeviceSn(), request.getGateway());

        if (firstOsdAfterOnline || waitLimitSync) {
            String dockSn = StringUtils.hasText(request.getGateway()) ? request.getGateway() : device.getParentSn();
            syncDroneLimitSettings(device.getDeviceSn(), dockSn, device.getWorkspaceId(), request.getData());
        }
    }

    /**
     * 飞行器上线时按机场设置同步限高限远值，与飞行器 OSD 中的当前值不同时才下发设置
     */
    private void syncDroneLimitSettings(String droneSn, String dockSn, String workspaceId, OsdDockDrone osd) {
        if (!StringUtils.hasText(dockSn) || !StringUtils.hasText(workspaceId)) {
            return;
        }
        CompletableFuture.runAsync(() -> {
            try {
                DockSetDTO settings = dockSetService.getDockSettings(workspaceId, dockSn);
                if (Objects.isNull(settings)) {
                    return;
                }
                GatewayManager gateway = SDKManager.getDeviceSDK(dockSn);
                Integer heightLimit = settings.getHeightLimit();
                if (Objects.nonNull(heightLimit) && !heightLimit.equals(osd.getHeightLimit())) {
                    PropertySetReplyResultEnum result = abstractPropertyService.propertySet(gateway,
                            PropertySetEnum.HEIGHT_LIMIT, new HeightLimitSet().setHeightLimit(heightLimit));
                    log.info("- [设备上线]设置飞行器限高, droneSn: {}, dockSn: {}, value: {}, result: {}",
                            droneSn, dockSn, heightLimit, result);
                }
                Integer distanceLimit = settings.getDistanceLimit();
                SwitchActionEnum distanceLimitState = settings.getDistanceLimitState();
                DockDistanceLimitStatus osdDistanceLimitStatus = osd.getDistanceLimitStatus();
                Integer osdDistanceLimit = Objects.nonNull(osdDistanceLimitStatus)
                        ? osdDistanceLimitStatus.getDistanceLimit() : null;
                SwitchActionEnum osdDistanceLimitState = Objects.nonNull(osdDistanceLimitStatus)
                        ? osdDistanceLimitStatus.getState() : null;
                boolean needDistanceLimit = Objects.nonNull(distanceLimit) && !distanceLimit.equals(osdDistanceLimit);
                boolean needDistanceLimitState = Objects.nonNull(distanceLimitState)
                        && distanceLimitState != osdDistanceLimitState;
                if (needDistanceLimit || needDistanceLimitState) {
                    DistanceLimitStatusData data = new DistanceLimitStatusData();
                    if (needDistanceLimit) {
                        data.setDistanceLimit(distanceLimit);
                    }
                    if (needDistanceLimitState) {
                        data.setState(distanceLimitState);
                    }
                    PropertySetReplyResultEnum result = abstractPropertyService.propertySet(gateway,
                            PropertySetEnum.DISTANCE_LIMIT_STATUS, new DistanceLimitStatusSet().setDistanceLimitStatus(data));
                    log.info("- [设备上线]设置飞行器限远, droneSn: {}, dockSn: {}, distanceLimit: {}, state: {}, result: {}",
                            droneSn, dockSn, needDistanceLimit ? distanceLimit : null,
                            needDistanceLimitState ? distanceLimitState : null, result);
                }
            } catch (Exception e) {
                log.error("- [设备上线]同步飞行器限高限远失败, droneSn: {}, dockSn: {}", droneSn, dockSn, e);
            }
        }, asyncThreadPool);
    }

    @Override
    public void osdRemoteControl(TopicOsdRequest<OsdRemoteControl> request, MessageHeaders headers) {
        String from = request.getFrom();
        Optional<DeviceDTO> deviceOpt = deviceRedisService.getDeviceOnline(from);
        if (deviceOpt.isEmpty()) {
            deviceOpt = deviceService.getDeviceBySn(from);
            if (deviceOpt.isEmpty()) {
                log.error("Please restart the drone.");
                return;
            }
        }
        DeviceDTO device = deviceOpt.get();
        if (StringUtils.hasText(device.getChildDeviceSn())) {
            deviceService.getDeviceBySn(device.getChildDeviceSn()).ifPresent(device::setChildren);
        }
        deviceRedisService.setDeviceOnline(device);

        OsdRemoteControl data = request.getData();
        deviceService.pushOsdDataToPilot(device.getWorkspaceId(), from,
                new DeviceOsdHost()
                        .setLatitude(data.getLatitude())
                        .setLongitude(data.getLongitude())
                        .setHeight(data.getHeight()));
        deviceService.pushOsdDataToWeb(device.getWorkspaceId(), BizCodeEnum.RC_OSD, from, data);

        // report gateway osd information.
        this.deviceClient.reportRcOsdInfo(data, device);
    }

    @Override
    public void osdRcDrone(TopicOsdRequest<OsdRcDrone> request, MessageHeaders headers) {
        String from = request.getFrom();
        Optional<DeviceDTO> deviceOpt = deviceRedisService.getDeviceOnline(from);
        if (deviceOpt.isEmpty()) {
            deviceOpt = deviceService.getDeviceBySn(from);
            if (deviceOpt.isEmpty()) {
                log.error("Please restart the drone.");
                return;
            }
        }
        DeviceDTO device = deviceOpt.get();
        if (!StringUtils.hasText(device.getWorkspaceId())) {
            log.error("Please bind the drone first.");
        }

        deviceRedisService.setDeviceOnline(device);

        OsdRcDrone data = request.getData();
        deviceService.pushOsdDataToPilot(device.getWorkspaceId(), from,
                new DeviceOsdHost()
                        .setLatitude(data.getLatitude())
                        .setLongitude(data.getLongitude())
                        .setElevation(data.getElevation())
                        .setHeight(data.getHeight())
                        .setAttitudeHead(data.getAttitudeHead())
                        .setElevation(data.getElevation())
                        .setHorizontalSpeed(data.getHorizontalSpeed())
                        .setVerticalSpeed(data.getVerticalSpeed()));
        deviceService.pushOsdDataToWeb(device.getWorkspaceId(), BizCodeEnum.DEVICE_OSD, from, data);

        // Report drone osd status.
        this.deviceClient.reportRcDroneOsdInfo(request.getData(), device.getDeviceSn());
    }

    @Override
    public void dockFirmwareVersionUpdate(TopicStateRequest<DockFirmwareVersion> request, MessageHeaders headers) {
        // If the reported version is empty, it will not be processed to prevent misleading page.
        if (!StringUtils.hasText(request.getData().getFirmwareVersion())) {
            return;
        }

        DeviceDTO device = DeviceDTO.builder()
                .deviceSn(request.getFrom())
                .firmwareVersion(request.getData().getFirmwareVersion())
                .firmwareStatus(request.getData().getNeedCompatibleStatus() ?
                        DeviceFirmwareStatusEnum.UNKNOWN : DeviceFirmwareStatusEnum.CONSISTENT_UPGRADE)
                .build();
        boolean isUpd = deviceService.updateDevice(device);
        if (!isUpd) {
            log.error("Data update of firmware version failed. SN: {}", request.getFrom());
        }
    }

    @Override
    public void rcAndDroneFirmwareVersionUpdate(TopicStateRequest<FirmwareVersion> request, MessageHeaders headers) {
        // If the reported version is empty, it will not be processed to prevent misleading page.
        if (!StringUtils.hasText(request.getData().getFirmwareVersion())) {
            return;
        }

        DeviceDTO device = DeviceDTO.builder()
                .deviceSn(request.getFrom())
                .firmwareVersion(request.getData().getFirmwareVersion())
                .build();
        boolean isUpd = deviceService.updateDevice(device);
        if (!isUpd) {
            log.error("Data update of firmware version failed. SN: {}", request.getFrom());
        }
    }

    @Override
    public void rcPayloadFirmwareVersionUpdate(TopicStateRequest<PayloadFirmwareVersion> request, MessageHeaders headers) {
        // If the reported version is empty, it will not be processed to prevent misleading page.
        if (!StringUtils.hasText(request.getData().getFirmwareVersion())) {
            return;
        }

        boolean isUpd = devicePayloadService.updateFirmwareVersion(request.getFrom(), request.getData());
        if (!isUpd) {
            log.error("Data update of payload firmware version failed. SN: {}", request.getFrom());
        }
    }

    @Override
    public void dockControlSourceUpdate(TopicStateRequest<DockDroneControlSource> request, MessageHeaders headers) {
        // If the control source is empty, it will not be processed.
        if (ControlSourceEnum.UNKNOWN == request.getData().getControlSource()) {
            return;
        }
        Optional<DeviceDTO> deviceOpt = deviceRedisService.getDeviceOnline(request.getFrom());
        if (deviceOpt.isEmpty()) {
            return;
        }
        Optional<DeviceDTO> dockOpt = deviceRedisService.getDeviceOnline(request.getGateway());
        if (dockOpt.isEmpty()) {
            return;
        }

        deviceService.updateFlightControl(dockOpt.get(), request.getData().getControlSource());
        devicePayloadService.updatePayloadControl(deviceOpt.get(),
                request.getData().getPayloads().stream()
                        .map(p -> DevicePayloadReceiver.builder()
                                .controlSource(p.getControlSource())
                                .payloadIndex(p.getPayloadIndex())
                                .sn(p.getSn())
                                .deviceSn(request.getFrom())
                                .build()).collect(Collectors.toList()));
    }

    @Override
    public void rcControlSourceUpdate(TopicStateRequest<RcDroneControlSource> request, MessageHeaders headers) {
        // If the control source is empty, it will not be processed.
        if (ControlSourceEnum.UNKNOWN == request.getData().getControlSource()) {
            return;
        }
        Optional<DeviceDTO> deviceOpt = deviceRedisService.getDeviceOnline(request.getFrom());
        if (deviceOpt.isEmpty()) {
            return;
        }
        Optional<DeviceDTO> dockOpt = deviceRedisService.getDeviceOnline(request.getGateway());
        if (dockOpt.isEmpty()) {
            return;
        }

        deviceService.updateFlightControl(dockOpt.get(), request.getData().getControlSource());
        devicePayloadService.updatePayloadControl(deviceOpt.get(),
                request.getData().getPayloads().stream()
                        .map(p -> DevicePayloadReceiver.builder()
                                .controlSource(p.getControlSource())
                                .payloadIndex(p.getPayloadIndex())
                                .sn(p.getSn())
                                .deviceSn(request.getFrom())
                                .build()).collect(Collectors.toList()));
    }

    private void dockGoOnline(DeviceDTO gateway, DeviceDTO subDevice) {
        if (DeviceDomainEnum.DOCK != gateway.getDomain()) {
            return;
        }
        if (!StringUtils.hasText(gateway.getWorkspaceId())) {
            log.error("The dock is not bound, please bind it first and then go online.");
            return;
        }
        if (!Objects.requireNonNullElse(subDevice.getBoundStatus(), false)) {
            // Directly bind the drone of the dock to the same workspace as the dock.
            deviceService.bindDevice(DeviceDTO.builder().deviceSn(subDevice.getDeviceSn()).workspaceId(gateway.getWorkspaceId()).build());
            log.info("- [设备上线]机场绑定新添加的飞行器，{}.", subDevice);
            subDevice.setWorkspaceId(gateway.getWorkspaceId());
        }
        deviceRedisService.setDeviceOnline(subDevice);
    }

    private void changeSubDeviceParent(String deviceSn, String gatewaySn) {
        List<DeviceDTO> gatewaysList = deviceService.getDevicesByParams(
                DeviceQueryParam.builder().childSn(deviceSn).build());
        gatewaysList.stream()
                .filter(gateway -> !gateway.getDeviceSn().equals(gatewaySn))
                .forEach(gateway -> {
                    gateway.setChildDeviceSn("");
                    deviceService.updateDevice(gateway);
                    deviceRedisService.getDeviceOnline(gateway.getDeviceSn())
                            .ifPresent(gatewayDevice -> {
                                gatewayDevice.setChildDeviceSn(null);
                                gatewayDevice.setChildren(null);
                                deviceRedisService.setDeviceOnline(gatewayDevice);
                            });
                });
    }

    public void deviceOnlineAgain(String workspaceId, String gatewaySn, String deviceSn) {
        DeviceDTO device = DeviceDTO.builder().loginTime(LocalDateTime.now()).deviceSn(deviceSn).build();
        DeviceDTO gateway = DeviceDTO.builder()
                .loginTime(LocalDateTime.now())
                .deviceSn(gatewaySn)
                .childDeviceSn(deviceSn).build();
        log.info("- [设备上线]更新机场和飞行器设备信息.");
        deviceService.updateDevice(gateway);
        deviceService.updateDevice(device);
        gateway = deviceRedisService.getDeviceOnline(gatewaySn).map(g -> {
            g.setChildDeviceSn(deviceSn);

            // 判断机场 index 是否有值，如果没有，初始化机场 index 字段值
            if (Objects.isNull(g.getDockIndex())) {
                Integer maxIndex = deviceService.getWorkspaceDockMaxIndex(workspaceId);
                g.setDockIndex(maxIndex);
                deviceService.updateDevice(DeviceDTO.builder().dockIndex(maxIndex).deviceSn(gatewaySn).build());
            }
            return g;
        }).get();
        device = deviceRedisService.getDeviceOnline(deviceSn).map(d -> {
            d.setParentSn(gatewaySn);
            return d;
        }).get();
        deviceRedisService.setDeviceOnline(gateway);
        deviceRedisService.setDeviceOnline(device);
        if (StringUtils.hasText(workspaceId)) {
            deviceService.subDeviceOnlineSubscribeTopic(SDKManager.getDeviceSDK(gatewaySn));
        }
        log.warn("{} is already online.", deviceSn);

        // add by Qfei, report device online.
        try {
            this.deviceClient.reportOnline(Optional.of(gateway));
            this.deviceClient.reportOnline(Optional.of(device));
        } catch (Exception e) {
            log.error("上报失败");
        }
    }

    /**
     * Convert the received gateway device object into a database entity object.
     * @param gateway
     * @return
     */
    private DeviceDTO deviceGatewayConvertToDevice(String gatewaySn, UpdateTopo gateway) {
        if (null == gateway) {
            throw new IllegalArgumentException();
        }
        return DeviceDTO.builder()
                .deviceSn(gatewaySn)
                .subType(gateway.getSubType())
                .type(gateway.getType())
                .thingVersion(gateway.getThingVersion())
                .domain(gateway.getDomain())
                .controlSource(getGatewayControlSource(gateway))
                .build();
    }

    /**
     * Get the control source of the gateway. If the index reported by the sub device is empty,
     * the remote controller is treated as control source B and other gateways as A.
     * @param gateway
     * @return
     */
    private ControlSourceEnum getGatewayControlSource(UpdateTopo gateway) {
        if (Objects.nonNull(gateway.getSubDevices()) && !gateway.getSubDevices().isEmpty()) {
            ControlSourceEnum index = gateway.getSubDevices().get(0).getIndex();
            if (Objects.nonNull(index) && ControlSourceEnum.UNKNOWN != index) {
                return index;
            }
        }
        return DeviceDomainEnum.REMOTER_CONTROL == gateway.getDomain() ? ControlSourceEnum.B : ControlSourceEnum.A;
    }

    /**
     * Convert the received drone device object into a database entity object.
     * @param device
     * @return
     */
    private DeviceDTO subDeviceConvertToDevice(UpdateTopoSubDevice device) {
        if (null == device) {
            throw new IllegalArgumentException();
        }
        return DeviceDTO.builder()
                .deviceSn(device.getSn())
                .type(device.getType())
                .subType(device.getSubType())
                .thingVersion(device.getThingVersion())
                .domain(device.getDomain())
                .build();
    }

    private Optional<DeviceDTO> onlineSaveDevice(DeviceDTO device, String childSn, String parentSn) {

        device.setChildDeviceSn(childSn);
        device.setLoginTime(LocalDateTime.now());

        Optional<DeviceDTO> deviceOpt = deviceService.getDeviceBySn(device.getDeviceSn());

        if (deviceOpt.isEmpty()) {
            device.setIconUrl(new DeviceIconUrl());
            // Set the icon of the gateway device displayed in the pilot's map, required in the TSA module.
            device.getIconUrl().setNormalIconUrl(IconUrlEnum.NORMAL_PERSON.getUrl());
            // Set the icon of the gateway device displayed in the pilot's map when it is selected, required in the TSA module.
            device.getIconUrl().setSelectIconUrl(IconUrlEnum.SELECT_PERSON.getUrl());
            device.setBoundStatus(false);

            // Query the model information of this gateway device.
            dictionaryService.getOneDictionaryInfoByTypeSubType(
                    device.getDomain().getDomain(), device.getType().getType(), device.getSubType().getSubType())
                    .ifPresent(entity -> {
                        device.setDeviceName(entity.getDeviceName());
                        device.setNickname(entity.getDeviceName());
                        device.setDeviceDesc(entity.getDeviceDesc());
                    });
        }

        boolean success = deviceService.saveOrUpdateDevice(device);
        if (!success) {
            return Optional.empty();
        }

        deviceOpt = deviceService.getDeviceBySn(device.getDeviceSn());
        DeviceDTO redisDevice = deviceOpt.get();
        redisDevice.setStatus(true);
        redisDevice.setParentSn(parentSn);

        // 处理机场 index 字段
        if (DeviceDomainEnum.DOCK == redisDevice.getDomain()
                && Objects.isNull(redisDevice.getDockIndex())
                && StringUtils.hasText(redisDevice.getWorkspaceId())) {
            Integer maxIndex = deviceService.getWorkspaceDockMaxIndex(redisDevice.getWorkspaceId());
            redisDevice.setDockIndex(maxIndex);
            deviceService.updateDevice(DeviceDTO.builder().dockIndex(maxIndex).deviceSn(redisDevice.getDeviceSn()).build());
        }

        deviceRedisService.setDeviceOnline(redisDevice);
        return deviceOpt;
    }

    private void fillDockOsd(String dockSn, OsdDock dock) {
        Optional<OsdDock> oldDockOpt = deviceRedisService.getDeviceOsd(dockSn, OsdDock.class);
        if (oldDockOpt.isEmpty()) {
            deviceRedisService.setDeviceOsd(dockSn, dock);
            return;
        }

        OsdDock oldDock = oldDockOpt.get();
        // 复制非空属性到oldDock对象
        BeanUtil.copyProperties(dock, oldDock, CopyOptions.create().setIgnoreNullValue(true));
        if (Objects.nonNull(dock.getDrcState())) {
            oldDock.setDrcState(dock.getDrcState());
        }
        deviceRedisService.setDeviceOsd(dockSn, oldDock);
    }

    /**
     * Live status update for dock and drone
     *
     * @param request data
     * @param headers The headers for a Message.
     */
    @Override
    public void dockLiveStatusUpdate(TopicStateRequest<DockLiveStatus> request, MessageHeaders headers) {
        log.error("*************** dockLiveStatusUpdate not implemented! ***************");
        log.info("DockLiveStatusUpdate: from: {}, data: {}", request.getFrom(), request.getData());
    }

    /**
     * Live status source update for remote control and drone
     *
     * @param request data
     * @param headers The headers for a Message.
     */
    @Override
    public void rcLiveStatusUpdate(TopicStateRequest<RcLiveStatus> request, MessageHeaders headers) {
        log.error("*************** rcLiveStatusUpdate not implemented! ***************");
        log.info("RcLiveStatusUpdate: from: {}, data: {}", request.getFrom(), request.getData());
    }

    /**
     * Wpmz firmware version update for drone
     *
     * @param request data
     * @param headers The headers for a Message.
     */
    @Override
    public void dockWpmzVersionUpdate(TopicStateRequest<DockDroneWpmzVersion> request, MessageHeaders headers) {
        log.error("*************** dockWpmzVersionUpdate not implemented! ***************");
        log.info("DockWpmzVersionUpdate: from: {}, data: {}", request.getFrom(), request.getData());
    }

    /**
     * Styles supported by the IR palette
     *
     * @param request data
     * @param headers The headers for a Message.
     */
    @Override
    public void dockThermalSupportedPaletteStyle(TopicStateRequest<DockDroneThermalSupportedPaletteStyle> request, MessageHeaders headers) {
        log.error("*************** dockThermalSupportedPaletteStyle not implemented! ***************");
        log.info("DockThermalSupportedPaletteStyle: from: {}, data: {}", request.getFrom(), request.getData());
    }

    /**
     * Under optimal RTH mode, aircraft will automatically plan the optimal return altitude.
     * When the environment and lighting do not meet the requirements of the visual system (such as direct sunlight in the evening or no light at night), the aircraft will perform a straight-line return at the altitude you have set.
     *
     * @param request data
     * @param headers The headers for Message.
     */
    @Override
    public TopicStateResponse<MqttReply> dockDroneRthMode(TopicStateRequest<DockDroneRthMode> request, MessageHeaders headers) {
        log.error("*************** dockDroneRthMode not implemented! ***************");
        log.info("DockDroneRthMode: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<>();
    }

    /**
     * Current RTH height mode
     *
     * @param request data
     * @param headers The headers for Message.
     */
    @Override
    public TopicStateResponse<MqttReply> dockDroneCurrentRthMode(TopicStateRequest<DockDroneCurrentRthMode> request, MessageHeaders headers) {
        log.error("*************** dockDroneCurrentRthMode not implemented! ***************");
        log.info("DockDroneCurrentRthMode: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<>();
    }

    /**
     * To-point flight mission out of control action
     *
     * @param request data
     * @param headers The headers for Message.
     */
    @Override
    public TopicStateResponse<MqttReply> dockDroneCommanderModeLostAction(TopicStateRequest<DockDroneCommanderModeLostAction> request, MessageHeaders headers) {
        log.error("*************** dockDroneCommanderModeLostAction not implemented! ***************");
        log.info("DockDroneCommanderModeLostAction: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<>();
    }

    /**
     * Current mode of to-point flight mission
     *
     * @param request data
     * @param headers The headers for Message.
     */
    @Override
    public TopicStateResponse<MqttReply> dockDroneCurrentCommanderFlightMode(TopicStateRequest<DockDroneCurrentCommanderFlightMode> request, MessageHeaders headers) {
        log.error("*************** dockDroneCurrentCommanderFlightMode not implemented! ***************");
        log.info("DockDroneCurrentCommanderFlightMode: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<>();
    }

    /**
     * Relative to (airport) takeoff point altitude.
     * ALT.
     *
     * @param request data
     * @param headers The headers for Message.
     */
    @Override
    public TopicStateResponse<MqttReply> dockDroneCommanderFlightHeight(TopicStateRequest<DockDroneCommanderFlightHeight> request, MessageHeaders headers) {
        log.error("*************** dockDroneCommanderFlightHeight not implemented! ***************");
        log.info("DockDroneCommanderFlightHeight: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<>();
    }

    /**
     * The reason why the drone enters current state
     *
     * @param request data
     * @param headers The headers for Message.
     */
    @Override
    public TopicStateResponse<MqttReply> dockDroneModeCodeReason(TopicStateRequest<DockDroneModeCodeReason> request, MessageHeaders headers) {
        log.error("*************** dockDroneModeCodeReason not implemented! ***************");
        log.info("DockDroneModeCodeReason: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<>();
    }

    /**
     * 4g dongle information
     *
     * @param request data
     * @param headers The headers for Message.
     */
    @Override
    public TopicStateResponse<MqttReply> dongleInfos(TopicStateRequest<DongleInfos> request, MessageHeaders headers) {
        log.info("DongleInfos: from: {}, data: {}", request.getFrom(), request.getData());
        List<DongleInfo> dongleInfos = request.getData().getDongleInfos();
        if (dongleInfos != null && !dongleInfos.isEmpty()) {
            if (request.getFrom().equals(request.getGateway())) {
                deviceRedisService.getDeviceOsd(request.getFrom(), OsdDock.class).ifPresent(oldDock ->
                        deviceRedisService.setDeviceOsd(request.getFrom(), oldDock.setDongleInfos(dongleInfos)));
            } else {
                deviceRedisService.getDeviceOsd(request.getFrom(), OsdDockDrone.class).ifPresent(oldDockDrone ->
                        deviceRedisService.setDeviceOsd(request.getFrom(), oldDockDrone.setDongleInfos(dongleInfos)));
            }
        }
        return new TopicStateResponse<>();
    }

    /**
     * silent mode
     *
     * @param request data
     * @param headers The headers for Message.
     */
    @Override
    public TopicStateResponse<MqttReply> dockSilentMode(TopicStateRequest<DockSilentMode> request, MessageHeaders headers) {
        log.error("*************** dockSilentMode not implemented! ***************");
        log.info("DockSilentMode: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<>();
    }

    public TopicStateResponse<MqttReply> wirelessLinkTopo(TopicStateRequest<WirelessLinkTopoInfo> request, MessageHeaders headers) {
        log.info("WirelessLinkTopo: from: {}, data: {}", request.getFrom(), request.getData());
        WirelessLinkTopo wirelessLinkTopo = request.getData().getWirelessLinkTopo();
        if (Objects.nonNull(wirelessLinkTopo)) {
            deviceRedisService.setDeviceWirelessLinkTopo(request.getFrom(), wirelessLinkTopo);

            if (request.getFrom().equals(request.getGateway())) {
                deviceRedisService.getDeviceOsd(request.getFrom(), OsdDock.class).ifPresent(oldDock ->
                        deviceRedisService.setDeviceOsd(request.getFrom(), oldDock.setWirelessLinkTopo(wirelessLinkTopo)));
            } else {
                deviceRedisService.getDeviceOsd(request.getFrom(), OsdDockDrone.class).ifPresent(oldDockDrone ->
                        deviceRedisService.setDeviceOsd(request.getFrom(), oldDockDrone.setWirelessLinkTopo(wirelessLinkTopo)));
            }
        }

        return new TopicStateResponse<MqttReply>().setData(MqttReply.success());
    }

    public TopicStateResponse<MqttReply> wirelessLinkTopoAll(TopicStateRequest<WirelessLinkTopoAll> request, MessageHeaders headers) {
        log.error("*************** wirelessLinkTopoAll not implemented! ***************");
        log.info("WirelessLinkTopoAll: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<MqttReply>().setData(MqttReply.success());
    }

    @Override
    public TopicStateResponse<MqttReply> dockAirTransferEnable(TopicStateRequest<AirTransferEnable> request, MessageHeaders headers) {
        log.error("*************** dockAirTransferEnable not implemented! ***************");
        log.info("DockAirTransferEnable: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<>();
    }

    @Override
    public TopicStateResponse<MqttReply> dockRtcmInfo(TopicStateRequest<RtcmInfo> request, MessageHeaders headers) {
        log.info("DockRtcmInfo: from: {}, data: {}", request.getFrom(), request.getData());
        if (Objects.nonNull(request.getData().getRtcmInfo())) {
            deviceRedisService.setDeviceRtcm(request.getFrom(), request.getData().getRtcmInfo());

            deviceRedisService.getDeviceOsd(request.getFrom(), OsdDock.class).ifPresent(osd ->
                    deviceRedisService.setDeviceOsd(request.getFrom(), osd.setRtcmInfo(request.getData().getRtcmInfo())));
        }
        return new TopicStateResponse<MqttReply>().setData(MqttReply.success());
    }

    public TopicStateResponse<MqttReply> dockIsBeidouVersion(TopicStateRequest<BeidouVersion> request, MessageHeaders headers) {
        log.error("*************** dockIsBeidouVersion not implemented! ***************");
        log.info("DockIsBeidouVersion: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<MqttReply>().setData(MqttReply.success());
    }

    @Override
    public TopicStateResponse<MqttReply> dockUomRealNameState(TopicStateRequest<UomRealNameState> request, MessageHeaders headers) {
        log.info("DockUomRealNameState: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<MqttReply>().setData(MqttReply.success());
    }

    @Override
    public TopicStateResponse<MqttReply> dockUomRealNameTag(TopicStateRequest<UomRealNameTag> request, MessageHeaders headers) {
        log.info("DockUomRealNameTag: from: {}, data: {}", request.getFrom(), request.getData());
        return new TopicStateResponse<MqttReply>().setData(MqttReply.success());
    }
}
