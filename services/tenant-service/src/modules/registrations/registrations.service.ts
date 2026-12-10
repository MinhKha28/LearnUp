import {
  BadRequestException,
  ConflictException,
  GoneException,
  Injectable,
  NotFoundException,
  ForbiddenException,
} from '@nestjs/common';
import { ConfigService } from '@nestjs/config';
import { v7 as uuidv7 } from 'uuid';
import { Prisma, Registration, User } from '../../../generated/prisma/client';
import { PrismaService } from '../../infrastructure/prisma/prisma.service';
import { PlatformSettingsService } from '../platform-settings/platform-settings.service';
import { OutboxService } from '../outbox/outbox.service';
import { IdentityClient } from '../../infrastructure/clients/identity/identity.client';
import {
  DAY_MS,
  HOUR_MS,
  MINUTE_MS,
  OrganizationStatus,
  PaymentKind,
  PaymentStatus,
  RegistrationStatus,
  SubscriptionStatus,
  UserRoleValue,
  UserStatus,
} from '../../common/constants/tenant.constants';
import { generateOtp, hashOtp, isOtpMatch } from '../../common/utils/otp.util';
import {
  MIN_RESPONSE_ENV,
  monotonicNowMs,
  parseMinResponseMs,
  sleepMs,
  waitUntilElapsed,
} from '../../common/utils/min-response.util';
import {
  renderAccountExistsEmail,
  renderOrganizerActivatedEmail,
  renderReopenLinkEmail,
  renderVerificationEmail,
} from '../../common/email-templates/registration-emails';
import { ICreateRegistrationResult } from './interfaces/create-registration-result.interface';

import { generateSecretToken, hashToken } from '../../common/utils/token.util';
import { CreateRegistrationDto } from './dto/create-registrations.dto';
import { IRegistrationSummary } from './interfaces/registration-summary.interface';
import { MockPaymentGateway } from '../payments/mock-payment.gateway';
import { PayRegistrationDto } from './dto/pay-registration.dto';
import { VerifyEmailOtpDto } from './dto/verify-email-otp.dto';
import { ResendRegistrationEmailDto } from './dto/resend-registration-email.dto';
import { IVerifyEmailOtpResult } from './interfaces/verify-email-otp-result.interface';
import { IPaymentResult } from './interfaces/payment-result.interface';
import { RegistrationsRepository } from './registrations.repository';

export const REGISTRATION_LOCK_POLL_MS = 100;
export const REGISTRATION_LOCK_EXTRA_WAIT_MS = 5000;
export const REGISTRATION_LOCK_WORK_BUDGET_MS = 15000;

@Injectable()
export class RegistrationsService {
  constructor(
    private readonly prisma: PrismaService, // chỉ để mở $transaction
    private readonly registrationsRepository: RegistrationsRepository,
    private readonly config: ConfigService,
    private readonly settingsService: PlatformSettingsService,
    private readonly outbox: OutboxService,
    private readonly identity: IdentityClient,
    private readonly paymentGateway: MockPaymentGateway,
  ) {}

  /** Đồng hồ và hàm chờ của phần đệm thời gian phản hồi; test thay bằng bản giả để không phải chờ thật. */
  private now: () => number = monotonicNowMs;
  private sleep: (ms: number) => Promise<void> = sleepMs;

  /**
   * BR-12: mọi phản hồi 202 của UC02 và UC03.1 chờ đủ ngưỡng tối thiểu tính từ lúc nhận request, để nhánh
   * "email đã có tài khoản" không trả về nhanh hơn nhánh tạo mới. Gọi sau khi đã nhả khóa theo email, nên không
   * giữ khóa lâu hơn. Lỗi 400 không đi qua đây vì không phụ thuộc email.
   */
  private async padNeutralResponse(startedAtMs: number): Promise<void> {
    const minMs = parseMinResponseMs(this.config.get(MIN_RESPONSE_ENV));
    await waitUntilElapsed(startedAtMs, minMs, this.now, this.sleep);
  }

  // ===========================================================================
  // UC02 - Đăng ký Organization (BR-4, BR-5, BR-6, BR-276, BR-337)
  // ===========================================================================
  async create(dto: CreateRegistrationDto): Promise<ICreateRegistrationResult> {
    const startedAtMs = this.now();
    const settings = await this.settingsService.get();
    // Phản hồi trung tính, dùng cho mọi trường hợp (BR-276).
    const result: ICreateRegistrationResult = {
      email: dto.organizer.email,
      otpTtlMinutes: settings.emailOtpTtlMinutes,
      message:
        'Nếu thông tin hợp lệ, mã xác thực đã được gửi tới email của bạn.',
    };
    const response = await this.withRegistrationEmailLock(
      dto.organizer.email,
      result,
      () => this.createLocked(dto, settings, result),
    );
    await this.padNeutralResponse(startedAtMs);
    return response;
  }

  /**
   * Giữ khóa theo email suốt lượt đăng ký: kiểm email → hủy đăng ký cũ → gọi identity → ghi đăng ký mới.
   * Khóa nằm trong một transaction riêng chỉ để giữ khóa; các bước bên trong vẫn commit riêng như cũ, nên
   * Organizer cũ đã xóa mềm được commit trước khi identity hỏi lại tenant existence (BR-38, BR-39).
   * Hai lượt cùng email chạy lần lượt, nên identity không bao giờ thấy credential của một lượt chưa commit.
   * Chờ quá lâu thì trả phản hồi trung tính như trường hợp hai request trùng nhau (BR-12).
   */
  private async withRegistrationEmailLock(
    email: string,
    neutral: ICreateRegistrationResult,
    work: () => Promise<ICreateRegistrationResult>,
  ): Promise<ICreateRegistrationResult> {
    const identityTimeoutMs = this.identity.timeoutMs;
    const lockWaitMs = identityTimeoutMs + REGISTRATION_LOCK_EXTRA_WAIT_MS;
    return this.prisma.$transaction(
      async (tx) => {
        const deadline = Date.now() + lockWaitMs;
        while (
          !(await this.registrationsRepository.tryLockRegistrationEmail(
            email,
            tx,
          ))
        ) {
          if (Date.now() >= deadline) return neutral;
          await new Promise((resolve) =>
            setTimeout(resolve, REGISTRATION_LOCK_POLL_MS),
          );
        }
        return work();
      },
      {
        maxWait: REGISTRATION_LOCK_EXTRA_WAIT_MS,
        timeout:
          lockWaitMs + identityTimeoutMs + REGISTRATION_LOCK_WORK_BUDGET_MS,
      },
    );
  }

  private async createLocked(
    dto: CreateRegistrationDto,
    settings: Awaited<ReturnType<PlatformSettingsService['get']>>,
    result: ICreateRegistrationResult,
  ): Promise<ICreateRegistrationResult> {
    // BR-3, BR-4: phải chọn một gói đang được cung cấp.
    const plan = await this.registrationsRepository.findPlanById(dto.planId);
    if (!plan || !plan.isOffered) {
      throw new BadRequestException({
        code: 'PLAN_NOT_AVAILABLE',
        message: 'Gói dịch vụ không tồn tại hoặc đã ngừng cung cấp.',
      });
    }

    // BR-30: email là duy nhất trong các tài khoản chưa bị xóa.
    let replacesUnverified = false;
    const existingUser =
      await this.registrationsRepository.findActiveUserByEmail(
        dto.organizer.email,
      );
    if (existingUser) {
      const pending = await this.registrationsRepository.findPendingByOrganizer(
        existingUser.id,
      );
      if (!pending) {
        await this.notifyExistingAccount(
          existingUser,
          settings.maxLinkResendsPer24h,
        );
        return result;
      }

      if (pending.expiresAt.getTime() <= Date.now()) {
        // Trường hợp E: đăng ký cũ đã quá hạn (BR-7) → hủy, rồi tạo mới như bình thường.
        await this.expireRegistration(pending);
      } else {
        // BR-12, BR-40: mỗi thư tính vào giới hạn theo email trong 24 giờ gần nhất.
        const withinLimit = await this.isWithinResendLimit(
          dto.organizer.email,
          settings.maxLinkResendsPer24h,
        );
        if (!withinLimit) return result; // Trường hợp D: đã chạm giới hạn, không gửi, không tạo.

        if (pending.emailVerifiedAt) {
          // Trường hợp B: đã xác thực → gửi lại liên kết, không tạo đăng ký mới.
          await this.resendToPending(pending, settings.emailOtpTtlMinutes);
          return result;
        }
        // Trường hợp C: chưa xác thực → thay bằng đăng ký mới, thư của nó vẫn tính vào giới hạn.
        await this.expireRegistration(pending);
        replacesUnverified = true;
      }
    }

    // Mật khẩu không lưu ở tenant: sinh sẵn id rồi gửi sang identity TRƯỚC khi ghi DB.
    const organizationId = uuidv7();
    const organizerId = uuidv7();
    const registrationId = uuidv7(); // cần trước để gắn vào mã băm OTP
    try {
      await this.identity.setCredentials({
        userId: organizerId,
        password: dto.organizer.password,
        email: dto.organizer.email,
        fullName: dto.organizer.fullName,
        role: UserRoleValue.Organizer,
        organizationId,
      });
    } catch (error) {
      if (error instanceof ConflictException) return result;
      throw error;
    }

    const now = new Date();
    const expiresAt = new Date(
      now.getTime() + settings.pendingRegistrationTtlHours * HOUR_MS,
    );
    const { rawToken, tokenHash } = generateSecretToken();
    // BR-337: mã 6 số, hạn theo tham số 21, chỉ lưu HMAC.
    const otp = generateOtp();
    const otpExpiresAt = new Date(
      now.getTime() + settings.emailOtpTtlMinutes * MINUTE_MS,
    );

    try {
      await this.prisma.$transaction(async (tx) => {
        const organization =
          await this.registrationsRepository.createOrganization(
            {
              id: organizationId,
              name: dto.organization.name,
              taxCode: dto.organization.taxCode,
              address: dto.organization.address,
              contactPhone: dto.organization.contactPhone,
              contactEmail: dto.organization.contactEmail ?? null,
              status: OrganizationStatus.PendingPayment,
            },
            tx,
          );

        // BR-5: Organizer chưa kích hoạt, email chưa xác thực.
        await this.registrationsRepository.createOrganizer(
          {
            id: organizerId,
            organizationId: organization.id,
            email: dto.organizer.email,
            fullName: dto.organizer.fullName,
            role: UserRoleValue.Organizer,
            status: UserStatus.Pending,
          },
          tx,
        );

        // BR-275: chụp giá, thời hạn và 4 giới hạn của gói tại thời điểm tạo.
        await this.registrationsRepository.createRegistration(
          {
            id: registrationId,
            organizationId: organization.id,
            organizerUserId: organizerId,
            planId: plan.id,
            price: plan.price,
            durationDays: plan.durationDays,
            maxLearners: plan.maxLearners,
            maxInstructors: plan.maxInstructors,
            maxCourseChains: plan.maxCourseChains,
            maxStorageBytes: plan.maxStorageBytes,
            status: RegistrationStatus.PendingPayment,
            expiresAt,
            reopenTokenHash: tokenHash,
            otpHash: hashOtp(this.otpSecret(), registrationId, otp),
            otpExpiresAt,
          },
          tx,
        );

        // BR-6: thư thứ nhất chứa mã xác thực và liên kết mở lại đăng ký.
        const email = renderVerificationEmail({
          fullName: dto.organizer.fullName,
          organizationName: organization.name,
          code: otp,
          codeTtlMinutes: settings.emailOtpTtlMinutes,
          reopenLink: this.reopenLink(rawToken),
          registrationExpiresAt: expiresAt,
        });
        await this.outbox.enqueueEmail(tx, {
          aggregateType: 'Organization',
          aggregateId: organization.id,
          organizationId: organization.id,
          email: {
            to: dto.organizer.email,
            subject: email.subject,
            templateCode: email.templateCode,
            body: email.html,
            expiresAt: otpExpiresAt.toISOString(),
            ...(replacesUnverified ? { countsTowardResendLimit: true } : {}),
          },
        });
      });
    } catch (error) {
      // P2002: hai request cùng email gửi đồng thời; request đến sau trả phản hồi trung tính.
      if (
        error instanceof Prisma.PrismaClientKnownRequestError &&
        error.code === 'P2002'
      ) {
        return result;
      }
      throw error;
    }
    return result;
  }

  // ===========================================================================
  // UC03.1 - Gửi lại liên kết đăng ký (BR-40, BR-12, BR-13)
  // ===========================================================================
  /**
   * Chỉ gửi khi email gắn với đăng ký Pending Payment còn hạn (BR-8); giới hạn chung với UC02 theo email
   * trong 24 giờ. Mọi trường hợp trả cùng một phản hồi trung tính, kể cả khi không gửi.
   */
  async resendEmail(
    dto: ResendRegistrationEmailDto,
  ): Promise<ICreateRegistrationResult> {
    const startedAtMs = this.now();
    const settings = await this.settingsService.get();
    const result: ICreateRegistrationResult = {
      email: dto.email,
      otpTtlMinutes: settings.emailOtpTtlMinutes,
      message:
        'Nếu email gắn với một đăng ký đang chờ thanh toán, thư đăng ký mới đã được gửi.',
    };
    const response = await this.withRegistrationEmailLock(
      dto.email,
      result,
      async () => {
        const user = await this.registrationsRepository.findActiveUserByEmail(
          dto.email,
        );
        if (!user) return result;
        const pending =
          await this.registrationsRepository.findPendingByOrganizer(user.id);
        if (!pending) return result;
        if (pending.expiresAt.getTime() <= Date.now()) {
          await this.expireRegistration(pending);
          return result;
        }
        const withinLimit = await this.isWithinResendLimit(
          dto.email,
          settings.maxLinkResendsPer24h,
        );
        if (!withinLimit) return result;

        await this.resendToPending(pending, settings.emailOtpTtlMinutes);
        return result;
      },
    );
    await this.padNeutralResponse(startedAtMs);
    return response;
  }

  /**
   * Thanh toán và xác thực không đi qua khóa email, nên phải khóa dòng rồi đọc lại trước khi ghi:
   * không còn Pending Payment trong hạn thì không ghi, không gửi; loại thư theo trạng thái vừa đọc.
   */
  private async resendToPending(
    registration: Prisma.RegistrationGetPayload<{
      include: { organization: true; organizer: true };
    }>,
    otpTtlMinutes: number,
  ): Promise<void> {
    await this.prisma.$transaction(async (tx) => {
      const current = await this.registrationsRepository.findByIdForUpdate(
        registration.id,
        tx,
      );
      if (
        current.status !== RegistrationStatus.PendingPayment ||
        current.expiresAt.getTime() <= Date.now()
      ) {
        return;
      }
      if (current.emailVerifiedAt) {
        await this.resendReopenLink(registration, tx);
        return;
      }
      await this.resendVerificationCode(registration, otpTtlMinutes, tx);
    });
  }

  /** Email chưa xác thực: mã mới và liên kết mới, mã và liên kết cũ mất hiệu lực (BR-13). */
  private async resendVerificationCode(
    registration: Prisma.RegistrationGetPayload<{
      include: { organization: true; organizer: true };
    }>,
    otpTtlMinutes: number,
    tx: Prisma.TransactionClient,
  ): Promise<void> {
    const { rawToken, tokenHash } = generateSecretToken();
    const otp = generateOtp();
    const otpExpiresAt = new Date(Date.now() + otpTtlMinutes * MINUTE_MS);
    const email = renderVerificationEmail({
      fullName: registration.organizer.fullName,
      organizationName: registration.organization.name,
      code: otp,
      codeTtlMinutes: otpTtlMinutes,
      reopenLink: this.reopenLink(rawToken),
      registrationExpiresAt: registration.expiresAt,
    });

    await this.registrationsRepository.updateVerificationCode(
      registration.id,
      {
        reopenTokenHash: tokenHash,
        otpHash: hashOtp(this.otpSecret(), registration.id, otp),
        otpExpiresAt,
      },
      tx,
    );
    await this.outbox.enqueueEmail(tx, {
      aggregateType: 'Organization',
      aggregateId: registration.organizationId,
      organizationId: registration.organizationId,
      email: {
        to: registration.organizer.email,
        subject: email.subject,
        templateCode: email.templateCode,
        body: email.html,
        expiresAt: otpExpiresAt.toISOString(),
        countsTowardResendLimit: true,
      },
    });
  }

  // ===========================================================================
  // UC02.1 - Xem tóm tắt đăng ký theo liên kết (màn thanh toán)
  // ===========================================================================
  async getByToken(rawToken: string): Promise<IRegistrationSummary> {
    const registration = await this.findByTokenOrThrow(rawToken);
    await this.assertNotExpired(registration);
    // BR-6: liên kết chỉ có trong thư gửi tới chính email đó, nên mở liên kết = đã xác thực email.
    if (
      registration.status === RegistrationStatus.PendingPayment &&
      !registration.emailVerifiedAt
    ) {
      await this.registrationsRepository.markVerifiedByLink(
        registration.id,
        new Date(),
      );
    }

    return {
      registrationId: registration.id,
      status: registration.status,
      expiresAt: registration.expiresAt,
      organizationName: registration.organization.name,
      organizerEmail: registration.organizer.email,
      plan: {
        name: registration.plan.name,
        price: Number(registration.price),
        durationDays: registration.durationDays,
        maxLearners: registration.maxLearners,
        maxInstructors: registration.maxInstructors,
        maxCourseChains: registration.maxCourseChains,
        maxStorageBytes: Number(registration.maxStorageBytes),
      },
    };
  }

  // ===========================================================================
  // UC02.1 - Thực hiện thanh toán
  // ===========================================================================
  async pay(dto: PayRegistrationDto): Promise<IPaymentResult> {
    const registration = await this.findByTokenOrThrow(dto.token);
    await this.assertNotExpired(registration);
    if (registration.status !== RegistrationStatus.PendingPayment) {
      throw new ConflictException({
        code: 'REGISTRATION_ALREADY_PAID',
        message: 'Đăng ký đã được thanh toán. Bạn có thể đăng nhập.',
      });
    }
    // BR-6: chỉ cho thanh toán khi email của đăng ký đã được xác thực.
    if (!registration.emailVerifiedAt) {
      throw new ForbiddenException({
        code: 'EMAIL_NOT_VERIFIED',
        message: 'Vui lòng xác thực email trước khi thanh toán.',
      });
    }

    const payment = await this.registrationsRepository.createPayment({
      organizationId: registration.organizationId,
      planId: registration.planId,
      kind: PaymentKind.Registration,
      registrationId: registration.id,
      amount: registration.price,
      status: PaymentStatus.Pending,
    });

    const result = await this.paymentGateway.charge({
      paymentId: payment.id,
      amount: payment.amount,
      simulateFailure: dto.simulateFailure,
    });

    if (!result.success) {
      await this.registrationsRepository.markPaymentFailed(
        payment.id,
        result.failureReason,
      );
      return {
        paymentId: payment.id,
        paymentStatus: PaymentStatus.Failed,
        failureReason: result.failureReason,
      };
    }
    const paidAt = new Date();

    const subscription = await this.prisma.$transaction(async (tx) => {
      // ① Chống thanh toán hai lần: chỉ đổi khi còn PendingPayment.
      const updated = await this.registrationsRepository.markPaidIfPending(
        registration.id,
        paidAt,
        tx,
      );
      if (updated === 0) {
        throw new ConflictException({
          code: 'REGISTRATION_ALREADY_PAID',
          message: 'Đăng ký đã được thanh toán.',
        });
      }

      // ② BR-9: kỳ Subscription bắt đầu lúc thanh toán thành công; nhận giá trị đã chốt (BR-275).
      const created = await this.registrationsRepository.createSubscription(
        {
          organizationId: registration.organizationId,
          planId: registration.planId,
          source: PaymentKind.Registration,
          status: SubscriptionStatus.Active,
          price: registration.price,
          durationDays: registration.durationDays,
          maxLearners: registration.maxLearners,
          maxInstructors: registration.maxInstructors,
          maxCourseChains: registration.maxCourseChains,
          maxStorageBytes: registration.maxStorageBytes,
          startsAt: paidAt,
          expiresAt: new Date(
            paidAt.getTime() + registration.durationDays * DAY_MS,
          ),
        },
        tx,
      );

      // ③ Giao dịch thành công, gắn với kỳ Subscription vừa tạo.
      await this.registrationsRepository.markPaymentSucceeded(
        payment.id,
        {
          paidAt,
          subscriptionId: created.id,
          providerReference: result.providerReference,
        },
        tx,
      );

      // ④ Tổ chức được kích hoạt.
      await this.registrationsRepository.activateOrganization(
        registration.organizationId,
        tx,
      );

      // ⑤ BR-20: tài khoản Organizer được kích hoạt ngay khi thanh toán thành công.
      await this.registrationsRepository.activateOrganizer(
        registration.organizerUserId,
        paidAt,
        tx,
      );

      // ⑥ Thư thông báo đã kích hoạt (không phải thư xác thực, BR-6).
      const email = renderOrganizerActivatedEmail({
        fullName: registration.organizer.fullName,
        organizationName: registration.organization.name,
        planName: registration.plan.name,
        subscriptionExpiresAt: created.expiresAt,
        loginUrl: `${this.frontendUrl()}/login`,
      });
      await this.outbox.enqueueEmail(tx, {
        aggregateType: 'User',
        aggregateId: registration.organizerUserId,
        organizationId: registration.organizationId,
        email: {
          to: registration.organizer.email,
          subject: email.subject,
          templateCode: email.templateCode,
          body: email.html,
        },
      });

      return created;
    });

    return {
      paymentId: payment.id,
      paymentStatus: PaymentStatus.Succeeded,
      subscription: {
        id: subscription.id,
        startsAt: subscription.startsAt,
        expiresAt: subscription.expiresAt,
      },
      organizerEmail: registration.organizer.email,
    };
  }

  // ===========================================================================
  // UC03 - Xác thực email bằng mã OTP (BR-6, BR-337)
  // ===========================================================================
  async verifyEmailOtp(dto: VerifyEmailOtpDto): Promise<IVerifyEmailOtpResult> {
    const settings = await this.settingsService.get();
    const now = new Date();
    // Một lỗi chung cho "không có đăng ký" và "sai mã": không lộ email nào đang đăng ký.
    const invalidOtp = new BadRequestException({
      code: 'OTP_INVALID',
      message: 'Mã xác thực không đúng.',
    });

    const registration =
      await this.registrationsRepository.findPendingByOrganizerEmail(dto.email);

    if (!registration || registration.expiresAt.getTime() <= now.getTime())
      throw invalidOtp;

    const { rawToken, tokenHash } = generateSecretToken();
    const outcome = await this.prisma.$transaction(async (tx) => {
      // Khóa dòng: các request song song phải xếp hàng, không cùng lúc vượt giới hạn sai.
      const current = await this.registrationsRepository.findByIdForUpdate(
        registration.id,
        tx,
      );

      if (
        current.status !== RegistrationStatus.PendingPayment ||
        !current.otpHash ||
        !current.otpExpiresAt
      ) {
        return 'invalid' as const; // đã xác thực rồi hoặc không còn mã
      }
      if (
        current.otpExpiresAt.getTime() <= now.getTime() ||
        current.otpFailedAttempts >= settings.emailOtpMaxFailedAttempts
      ) {
        return 'expired' as const; // BR-337: hết hạn hoặc sai quá số lần → phải yêu cầu mã mới
      }
      if (!isOtpMatch(this.otpSecret(), current.id, dto.otp, current.otpHash)) {
        await this.registrationsRepository.incrementOtpFailedAttempts(
          current.id,
          tx,
        );
        return 'wrong' as const;
      }

      // Đúng mã: xác thực, xóa mã, phát liên kết mở lại mới (liên kết trong thư 1 mất hiệu lực).
      await this.registrationsRepository.markVerifiedByOtp(
        current.id,
        now,
        tokenHash,
        tx,
      );
      return 'verified' as const;
    });

    if (outcome === 'verified') {
      return {
        paymentToken: rawToken,
        registrationExpiresAt: registration.expiresAt,
      };
    }
    if (outcome === 'expired') {
      throw new GoneException({
        code: 'OTP_EXPIRED',
        message: 'Mã xác thực đã hết hiệu lực. Vui lòng yêu cầu mã mới.',
      });
    }
    throw invalidOtp;
  }

  // ===========================================================================
  // Hàm hỗ trợ
  // ===========================================================================

  /** Tìm đăng ký theo liên kết: băm chuỗi gốc rồi tra cột reopen_token_hash. */
  private async findByTokenOrThrow(rawToken: string) {
    const registration =
      await this.registrationsRepository.findByReopenTokenHash(
        hashToken(rawToken),
      );
    if (!registration) {
      throw new NotFoundException({
        code: 'INVALID_LINK',
        message:
          'Liên kết đăng ký không hợp lệ hoặc đã được thay bằng liên kết mới hơn.',
      });
    }
    return registration;
  }

  /** BR-7: đăng ký chờ thanh toán đã quá hạn thì hủy và báo cho Guest. */
  private async assertNotExpired(registration: Registration): Promise<void> {
    const expired =
      registration.status === RegistrationStatus.Expired ||
      (registration.status === RegistrationStatus.PendingPayment &&
        registration.expiresAt.getTime() <= Date.now());
    if (!expired) return;

    if (registration.status === RegistrationStatus.PendingPayment) {
      await this.expireRegistration(registration);
    }
    throw new GoneException({
      code: 'REGISTRATION_EXPIRED',
      message: 'Đăng ký đã quá thời hạn chờ thanh toán. Vui lòng đăng ký lại.',
    });
  }

  /** BR-7: Registration -> Expired, Organization -> Cancelled, Organizer bị xóa mềm (BR-31). */
  private async expireRegistration(registration: Registration): Promise<void> {
    const now = new Date();
    await this.prisma.$transaction(async (tx) => {
      const updated = await this.registrationsRepository.markExpiredIfPending(
        registration.id,
        tx,
      );
      if (updated === 0) return; // đã có request khác xử lý
      await this.registrationsRepository.cancelOrganization(
        registration.organizationId,
        tx,
      );
      await this.registrationsRepository.softDeleteUser(
        registration.organizerUserId,
        now,
        tx,
      );
    });
  }

  /**
   * BR-12: email đã có tài khoản. Không tạo đăng ký, không gọi identity. Thư tính vào giới hạn theo email
   * trong 24 giờ (BR-40); đã chạm giới hạn thì không gửi, phản hồi vẫn trung tính.
   */
  private async notifyExistingAccount(
    user: User,
    maxPer24h: number,
  ): Promise<void> {
    const withinLimit = await this.isWithinResendLimit(user.email, maxPer24h);
    if (!withinLimit) return;
    const email = renderAccountExistsEmail({
      fullName: user.fullName,
      loginUrl: `${this.frontendUrl()}/login`,
      forgotPasswordUrl: `${this.frontendUrl()}/forgot-password`,
    });
    await this.prisma.$transaction(async (tx) => {
      await this.outbox.enqueueEmail(tx, {
        aggregateType: 'User',
        aggregateId: user.id,
        organizationId: user.organizationId,
        email: {
          to: user.email,
          subject: email.subject,
          templateCode: email.templateCode,
          body: email.html,
          countsTowardResendLimit: true,
        },
      });
    });
  }

  /** BR-12, BR-40: đếm theo email trong 24 giờ gần nhất, gọi trong khóa email để không vượt khi song song. */
  private async isWithinResendLimit(
    email: string,
    maxPer24h: number,
  ): Promise<boolean> {
    const count = await this.outbox.countResendEmails(
      email,
      new Date(Date.now() - DAY_MS),
    );
    return count < maxPer24h;
  }

  /** Trường hợp B (BR-276): email đã xác thực → ghi đè liên kết, gửi lại thư liên kết. */
  private async resendReopenLink(
    registration: Prisma.RegistrationGetPayload<{
      include: { organization: true; organizer: true };
    }>,
    tx: Prisma.TransactionClient,
  ): Promise<void> {
    const { rawToken, tokenHash } = generateSecretToken();
    const email = renderReopenLinkEmail({
      fullName: registration.organizer.fullName,
      organizationName: registration.organization.name,
      reopenLink: this.reopenLink(rawToken),
      registrationExpiresAt: registration.expiresAt,
    });

    // Ghi đè mã băm: liên kết cũ tự mất hiệu lực (tenant_db mục 3.5).
    await this.registrationsRepository.updateReopenToken(
      registration.id,
      tokenHash,
      tx,
    );
    await this.outbox.enqueueEmail(tx, {
      aggregateType: 'Organization',
      aggregateId: registration.organizationId,
      organizationId: registration.organizationId,
      email: {
        to: registration.organizer.email,
        subject: email.subject,
        templateCode: email.templateCode,
        body: email.html,
        expiresAt: registration.expiresAt.toISOString(),
        countsTowardResendLimit: true,
      },
    });
  }

  private otpSecret(): string {
    return this.config.getOrThrow<string>('EMAIL_OTP_SECRET');
  }

  private reopenLink(rawToken: string): string {
    return `${this.frontendUrl()}/register/pending-payment?token=${rawToken}`;
  }

  private frontendUrl(): string {
    return this.config.get<string>('FRONTEND_URL') ?? 'http://localhost:3000';
  }
}
