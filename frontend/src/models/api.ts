export interface ApiResponse<T> {
  success: boolean;
  message: string;
  data: T;
  timestamp: string;
}

export interface ValidationError {
  field: string;
  /** Stable, unlike the message. An older server sends none. */
  code?: string;
  message: string;
}

export interface ErrorResponse {
  status: number;
  error: string;
  /** The server's stable code (docs/error-codes.md), or one that fetchClient gives. */
  code?: string;
  message: string;
  path: string;
  timestamp: string;
  validationErrors?: ValidationError[];
  /** When trying again may help, if the server says it. */
  retryAfterSeconds?: number;
}

export class ApiError extends Error {
  status: number;
  errorName: string;
  code?: string;
  path: string;
  validationErrors?: ValidationError[];
  retryAfterSeconds?: number;

  constructor(errorResponse: ErrorResponse) {
    super(errorResponse.message);
    this.name = 'ApiError';
    this.status = errorResponse.status;
    this.errorName = errorResponse.error;
    this.code = errorResponse.code;
    this.path = errorResponse.path;
    this.validationErrors = errorResponse.validationErrors;
    this.retryAfterSeconds = errorResponse.retryAfterSeconds;
  }
}

/** 0 without an answer. */
export const statusOf = (error: unknown) => error instanceof ApiError ? error.status : 0;
/** The server may have done what was asked, or may still do it. Asking again needs the same idempotency key. */
export const retryableStatus = (status: number) => status === 0 || [408, 409, 425, 429].includes(status) || status >= 500;
