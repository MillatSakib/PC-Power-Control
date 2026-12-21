import crypto from 'node:crypto';

const mqttKey = crypto.randomBytes(32).toString('hex');
const appKey = crypto.randomBytes(32).toString('hex');

console.log('# Generated 256-bit AES-GCM keys (keep secret!)');
console.log(`MQTT_APP_KEY_HEX=${mqttKey}`);
console.log(`APP_PAYLOAD_KEY_HEX=${appKey}`);
console.log('');
console.log('# Copy MQTT_APP_KEY_HEX into NodeMCU/pc_power_control/secrets.h');
console.log('# Copy APP_PAYLOAD_KEY_HEX into AndroidAPP/.env');
