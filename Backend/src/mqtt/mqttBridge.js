import mqtt from 'mqtt';
import {
  buildMqttAad,
  decryptEnvelope,
  encryptEnvelope,
} from '../crypto/envelope.js';

export class MqttBridge {
  constructor(config, deviceService, logger = console) {
    this.config = config;
    this.deviceService = deviceService;
    this.logger = logger;
    this.client = null;
    this.brokerConnected = false;
  }

  start() {
    const options = {
      clientId: this.config.mqtt.clientId,
      clean: false,
      protocolVersion: 4, // MQTT 3.1.1 with QoS 2 support
      reconnectPeriod: 3000,
      connectTimeout: 10000,
      keepalive: 30,
      username: this.config.mqtt.username,
      password: this.config.mqtt.password,
      rejectUnauthorized: this.config.mqtt.rejectUnauthorized,
      ca: this.config.mqtt.ca,
    };

    this.client = mqtt.connect(this.config.mqtt.url, options);

    this.client.on('connect', () => {
      this.brokerConnected = true;
      this.logger.log(`[MQTT] Connected to ${this.config.mqtt.url}`);

      const subs = [
        this.config.topics.status,
        this.config.topics.telemetry,
        this.config.topics.ack,
      ];
      this.client.subscribe(subs, { qos: 2 }, (err, granted) => {
        if (err) {
          this.logger.error('[MQTT] Subscribe failed:', err.message);
          return;
        }
        const summary = (granted || []).map((g) => `${g.topic}(QoS ${g.qos})`).join(', ');
        this.logger.log(`[MQTT] Subscribed: ${summary}`);
      });
    });

    this.client.on('reconnect', () => {
      this.logger.log('[MQTT] Reconnecting to broker...');
    });

    this.client.on('offline', () => {
      this.brokerConnected = false;
      this.logger.warn('[MQTT] Broker connection offline.');
    });

    this.client.on('close', () => {
      this.brokerConnected = false;
    });

    this.client.on('error', (err) => {
      this.logger.error('[MQTT] Error:', err.message);
    });

    this.client.on('message', (topic, messageBuffer) => {
      this._handleIncomingMessage(topic, messageBuffer);
    });
  }

  _handleIncomingMessage(topic, messageBuffer) {
    let envelope;
    try {
      envelope = JSON.parse(messageBuffer.toString('utf8'));
    } catch {
      this.logger.warn(`[MQTT] Rejected non-JSON message on ${topic}`);
      return;
    }

    let payload;
    try {
      payload = decryptEnvelope({
        envelope,
        key: this.config.crypto.mqttKey,
        expectedKeyId: this.config.crypto.mqttKeyId,
        aad: buildMqttAad('d2c', topic),
      });
    } catch (err) {
      this.logger.warn(`[MQTT] Rejected invalid/unauthentic envelope on ${topic}: ${err.message}`);
      return;
    }

    if (topic === this.config.topics.status) {
      this.deviceService.handleDeviceStatus(payload);
    } else if (topic === this.config.topics.telemetry) {
      this.deviceService.handleDeviceTelemetry(payload);
    } else if (topic === this.config.topics.ack) {
      this.deviceService.handleDeviceAck(payload);
    }
  }

  publishCommand(commandPayload) {
    return new Promise((resolve, reject) => {
      if (!this.client || !this.brokerConnected) {
        reject(new Error('MQTT broker is not connected.'));
        return;
      }

      const topic = this.config.topics.cmd;
      const envelope = encryptEnvelope({
        payload: commandPayload,
        key: this.config.crypto.mqttKey,
        keyId: this.config.crypto.mqttKeyId,
        aad: buildMqttAad('c2d', topic),
      });

      this.client.publish(
        topic,
        JSON.stringify(envelope),
        { qos: 2, retain: false },
        (err) => {
          if (err) {
            reject(err);
            return;
          }
          resolve();
        }
      );
    });
  }

  stop() {
    return new Promise((resolve) => {
      if (!this.client) {
        resolve();
        return;
      }
      this.client.end(false, {}, () => resolve());
    });
  }
}
