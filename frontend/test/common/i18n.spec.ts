import { describe, expect, it } from 'vitest';
import i18n, { datetimeFormats, Locale, mapToLocale, messages, numberFormats } from '../../src/i18n';

describe('Swedish locale', () => {
  it.each(['sv', 'sv-SE', 'sv_SE', 'sv-FI'])('maps %s to Swedish', locale => {
    expect(mapToLocale(locale)).toBe(Locale.SV_SE);
  });

  it('keeps the existing fallback for unsupported languages', () => {
    expect(mapToLocale('xx-XX')).toBe(Locale.EN_US);
  });

  it('registers Swedish messages and formatting', () => {
    expect(messages[Locale.SV_SE]['common.add']).toBe('Lägg till');
    expect(datetimeFormats?.[Locale.SV_SE]).toBeDefined();
    expect(numberFormats?.[Locale.SV_SE]).toBeDefined();
    const previous = i18n.global.locale.value;
    try {
      i18n.global.locale.value = Locale.SV_SE;
      expect(i18n.global.t('common.add')).toBe('Lägg till');
    } finally {
      i18n.global.locale.value = previous;
    }
  });
});
