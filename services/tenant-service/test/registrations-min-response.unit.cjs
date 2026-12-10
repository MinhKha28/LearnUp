const assert = require('node:assert/strict');
const { test } = require('node:test');
const {
  RegistrationsService,
} = require('../dist/src/modules/registrations/registrations.service');
const {
  DEFAULT_MIN_RESPONSE_MS,
  parseMinResponseMs,
  waitUntilElapsed,
} = require('../dist/src/common/utils/min-response.util');
const { validateRuntimeConfig } = require('../dist/src/runtime.config');

const MIN_MS = 500;
const STARTED_AT = 1_000;

const dto = (email) => ({
  planId: '01900000-0000-7000-8000-00000000p001',
  organization: {
    name: 'Timing',
    taxCode: '0101010101',
    address: 'HN',
    contactPhone: '0900000000',
  },
  organizer: { email, password: 'Matkhau@123', fullName: 'Someone' },
});
const settings = {
  emailOtpTtlMinutes: 10,
  maxLinkResendsPer24h: 5,
  pendingRegistrationTtlHours: 168,
};
const account = {
  id: '01900000-0000-7000-8000-0000000000a1',
  organizationId: '01900000-0000-7000-8000-0000000000b1',
  email: 'owner@exists.test',
  fullName: 'Chủ Tài Khoản',
  role: 'Organizer',
  status: 'Active',
  deletedAt: null,
};

const createService = ({
  existing = null,
  planOffered = true,
  workMs = {},
  minMs = String(MIN_MS),
} = {}) => {
  let clock = STARTED_AT;
  const log = [];
  const slept = [];
  const spend = (step) => {
    clock += workMs[step] ?? 0;
  };
  const repository = {
    tryLockRegistrationEmail: async () => true,
    findPlanById: async () => ({
      id: dto('x').planId,
      isOffered: planOffered,
      price: 1n,
      durationDays: 30,
      maxLearners: 1,
      maxInstructors: 1,
      maxCourseChains: 1,
      maxStorageBytes: 1n,
    }),
    findActiveUserByEmail: async () => {
      spend('findActiveUserByEmail');
      return existing;
    },
    findPendingByOrganizer: async () => null,
    createOrganization: async (data) => ({ ...data }),
    createOrganizer: async () => undefined,
    createRegistration: async () => undefined,
  };
  const prisma = {
    $transaction: async (fn, options) => {
      if (!options) return fn({});
      log.push('lock-open');
      const value = await fn({});
      log.push('lock-released');
      return value;
    },
  };
  const values = {
    EMAIL_OTP_SECRET: 'unit-test-otp-secret-0123456789abcdef',
    FRONTEND_URL: 'https://app.learnup.test',
    REGISTRATION_MIN_RESPONSE_MS: minMs,
  };
  const config = {
    get: (key) => values[key],
    getOrThrow: (key) => values[key],
  };
  const outbox = {
    countResendEmails: async () => 0,
    enqueueEmail: async () => spend('enqueueEmail'),
  };
  const identity = {
    timeoutMs: 50,
    setCredentials: async () => spend('setCredentials'),
  };
  const service = new RegistrationsService(
    prisma,
    repository,
    config,
    { get: async () => settings },
    outbox,
    identity,
    {},
  );
  service.now = () => clock;
  service.sleep = async (ms) => {
    log.push('sleep');
    slept.push(ms);
    clock += ms;
  };
  return { service, log, slept, elapsed: () => clock - STARTED_AT };
};

test('the threshold defaults to 500 ms and accepts whole milliseconds, 0 turning it off', () => {
  assert.equal(DEFAULT_MIN_RESPONSE_MS, 500);
  assert.equal(parseMinResponseMs(undefined), 500);
  assert.equal(parseMinResponseMs(''), 500);
  assert.equal(parseMinResponseMs('0'), 0);
  assert.equal(parseMinResponseMs(' 750 '), 750);
  assert.equal(parseMinResponseMs(300), 300);
});

test('a threshold that is not a whole number of milliseconds stops the tenant at start-up', () => {
  for (const value of ['-1', 'abc', '1.5', '500ms', -1, 1.5]) {
    assert.throws(
      () => parseMinResponseMs(value),
      /REGISTRATION_MIN_RESPONSE_MS/,
      String(value),
    );
    assert.throws(
      () =>
        validateRuntimeConfig({
          EMAIL_OTP_SECRET: 'o'.repeat(32),
          NODE_ENV: 'test',
          INTERNAL_SERVICE_KEY: 'learnup-internal-secret',
          REGISTRATION_MIN_RESPONSE_MS: value,
        }),
      /REGISTRATION_MIN_RESPONSE_MS/,
      String(value),
    );
  }
});

test('waitUntilElapsed sleeps only for the missing part of the threshold', async () => {
  const slept = [];
  const sleep = async (ms) => slept.push(ms);
  await waitUntilElapsed(1_000, 500, () => 1_120, sleep);
  await waitUntilElapsed(1_000, 500, () => 1_500, sleep);
  await waitUntilElapsed(1_000, 500, () => 1_900, sleep);
  await waitUntilElapsed(1_000, 0, () => 1_000, sleep);
  assert.deepEqual(slept, [380]);
});

test('waitUntilElapsed with the real clock waits at least the threshold', async () => {
  const startedAt = performance.now();
  await waitUntilElapsed(startedAt, 60);
  assert.ok(performance.now() - startedAt >= 59);
});

test('UC02: an existing account and a new email both answer after the same minimum time (BR-12)', async () => {
  const existing = createService({
    existing: account,
    workMs: { findActiveUserByEmail: 5, enqueueEmail: 15 },
  });
  const fresh = createService({
    workMs: { findActiveUserByEmail: 5, setCredentials: 70, enqueueEmail: 10 },
  });

  const forExisting = await existing.service.create(dto(account.email));
  const forFresh = await fresh.service.create(dto('new@learnup.test'));

  assert.deepEqual(existing.slept, [MIN_MS - 20]);
  assert.deepEqual(fresh.slept, [MIN_MS - 85]);
  assert.equal(existing.elapsed(), MIN_MS);
  assert.equal(fresh.elapsed(), MIN_MS);
  assert.deepEqual(Object.keys(forExisting), Object.keys(forFresh));
});

test('UC02 waits only after the per-email lock is released', async () => {
  const { service, log } = createService({ existing: account });

  await service.create(dto(account.email));

  assert.deepEqual(log, ['lock-open', 'lock-released', 'sleep']);
});

test('UC02 does not wait when the work already took longer than the threshold', async () => {
  const { service, slept } = createService({
    workMs: { setCredentials: 700 },
  });

  await service.create(dto('slow@learnup.test'));

  assert.deepEqual(slept, []);
});

test('UC02 does not wait when the threshold is 0', async () => {
  const { service, slept } = createService({
    existing: account,
    minMs: '0',
  });

  await service.create(dto(account.email));

  assert.deepEqual(slept, []);
});

test('UC02 answers PLAN_NOT_AVAILABLE at once, because it does not depend on the email', async () => {
  const { service, slept } = createService({ planOffered: false });

  await assert.rejects(service.create(dto('new@learnup.test')), (error) => {
    assert.equal(error.getResponse().code, 'PLAN_NOT_AVAILABLE');
    return true;
  });
  assert.deepEqual(slept, []);
});

test('UC03.1: an unknown email and an account without a pending registration answer after the same minimum time (BR-12)', async () => {
  const unknown = createService({ workMs: { findActiveUserByEmail: 3 } });
  const known = createService({
    existing: account,
    workMs: { findActiveUserByEmail: 3 },
  });

  await unknown.service.resendEmail({ email: 'nobody@learnup.test' });
  await known.service.resendEmail({ email: account.email });

  assert.equal(unknown.elapsed(), MIN_MS);
  assert.equal(known.elapsed(), MIN_MS);
  assert.deepEqual(known.log, ['lock-open', 'lock-released', 'sleep']);
});
