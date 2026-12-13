import QRCode from 'qrcode';

/**
 * Generates a crisp, real, scannable inline SVG QR code using the `qrcode` package.
 */
export async function renderQrSvg(content: string, size = 216): Promise<string> {
  try {
    const svg = await QRCode.toString(content, {
      type: 'svg',
      width: size,
      margin: 2,
      errorCorrectionLevel: 'M',
      color: {
        dark: '#0f172a',
        light: '#ffffff',
      },
    });
    return svg;
  } catch {
    return `<div class="qr-error">QR kodu oluşturulamadı</div>`;
  }
}
