import { I18nOptions, createI18n } from 'vue-i18n';
import deDe from './de-DE.json';
import enUs from './en-US.json';
import frFr from './fr-FR.json';
import itIt from './it-IT.json';
import koKr from './ko-KR.json';
import lvLv from './lv-LV.json';
import nlNl from './nl-NL.json';
import ptBr from './pt-BR.json';
import ptPt from './pt-PT.json';
import ruRu from './ru-RU.json';
import svSe from './sv-SE.json';
import trTr from './tr-TR.json';
import uaUa from './uk-UA.json';
import zhTw from './zh-TW.json';

export enum Locale {
  EN_US = 'en-US',
  DE_DE = 'de-DE',
  FR_FR = 'fr-FR',
  IT_IT = 'it-IT',
  KO_KR = 'ko-KR',
  LV_LV = 'lv-LV',
  NL_NL = 'nl-NL',
  PT_BR = 'pt-BR',
  PT_PT = 'pt-PT',
  RU_RU = 'ru-RU',
  SV_SE = 'sv-SE',
  TR_TR = 'tr-TR',
  UK_UA = 'uk-UA',
  ZH_TW = 'zh-TW',
}

export const messages = {
  [Locale.EN_US]: enUs,
  [Locale.DE_DE]: deDe,
  [Locale.FR_FR]: frFr,
  [Locale.IT_IT]: itIt,
  [Locale.KO_KR]: koKr,
  [Locale.LV_LV]: lvLv,
  [Locale.NL_NL]: nlNl,
  [Locale.PT_BR]: ptBr,
  [Locale.PT_PT]: ptPt,
  [Locale.RU_RU]: ruRu,
  [Locale.SV_SE]: svSe,
  [Locale.TR_TR]: trTr,
  [Locale.UK_UA]: uaUa,
  [Locale.ZH_TW]: zhTw
};

const defaultShortDatetimeFormat = {
  short: {
    year: 'numeric',
    month: 'long',
    day: 'numeric'
  },
  long: {
    year: 'numeric',
    month: 'long',
    day: 'numeric',
    hour: '2-digit', 
    minute: '2-digit', 
    second: '2-digit' 
  }
} as const;

export const datetimeFormats: I18nOptions['datetimeFormats'] = {
  [Locale.EN_US]: defaultShortDatetimeFormat,
  [Locale.DE_DE]: defaultShortDatetimeFormat,
  [Locale.FR_FR]: defaultShortDatetimeFormat,
  [Locale.IT_IT]: defaultShortDatetimeFormat,
  [Locale.KO_KR]: defaultShortDatetimeFormat,
  [Locale.LV_LV]: defaultShortDatetimeFormat,
  [Locale.NL_NL]: defaultShortDatetimeFormat,
  [Locale.PT_BR]: defaultShortDatetimeFormat,
  [Locale.PT_PT]: defaultShortDatetimeFormat,
  [Locale.RU_RU]: defaultShortDatetimeFormat,
  [Locale.SV_SE]: defaultShortDatetimeFormat,
  [Locale.TR_TR]: defaultShortDatetimeFormat,
  [Locale.UK_UA]: defaultShortDatetimeFormat,
  [Locale.ZH_TW]: defaultShortDatetimeFormat,
};

const defaultNumberFormat = {
  percent: {
    style: 'percent',
    useGrouping: false
  }
} as const;

export const numberFormats: I18nOptions['numberFormats'] = {
  [Locale.EN_US]: defaultNumberFormat,
  [Locale.DE_DE]: defaultNumberFormat,
  [Locale.FR_FR]: defaultNumberFormat,
  [Locale.IT_IT]: defaultNumberFormat,
  [Locale.KO_KR]: defaultNumberFormat,
  [Locale.LV_LV]: defaultNumberFormat,
  [Locale.NL_NL]: defaultNumberFormat,
  [Locale.PT_BR]: defaultNumberFormat,
  [Locale.PT_PT]: defaultNumberFormat,
  [Locale.RU_RU]: defaultNumberFormat,
  [Locale.SV_SE]: defaultNumberFormat,
  [Locale.TR_TR]: defaultNumberFormat,
  [Locale.UK_UA]: defaultNumberFormat,
  [Locale.ZH_TW]: defaultNumberFormat
};

export const mapToLocale = (locale: string): Locale => {
  if (!locale) {
    return Locale.EN_US;
  }

  const normalized = locale.replace('_', '-');

  if ((Object.values(Locale) as string[]).includes(normalized)) {
    return normalized as Locale;
  }

  const base = normalized.split('-')[0];

  switch (base) {
    case 'de': return Locale.DE_DE;
    case 'en': return Locale.EN_US;
    case 'fr': return Locale.FR_FR;
    case 'it': return Locale.IT_IT;
    case 'ko': return Locale.KO_KR;
    case 'lv': return Locale.LV_LV;
    case 'nl': return Locale.NL_NL;
    case 'pt': return Locale.PT_PT;
    case 'ru': return Locale.RU_RU;
    case 'sv': return Locale.SV_SE;
    case 'tr': return Locale.TR_TR;
    case 'uk': return Locale.UK_UA;
    case 'zh': return Locale.ZH_TW;
    default: return Locale.EN_US;
  }
};

export const detectBrowserLocale = (): Locale => {
  const raw = getBrowserLocale();

  return mapToLocale(raw);
};

function getBrowserLocale(): string {
  if (typeof navigator === 'undefined') {
    return Locale.EN_US;
  } else if (navigator.languages && navigator.languages.length > 0) {
    return navigator.languages[0];
  } else if (navigator.language) {
    return navigator.language;
  } else {
    return Locale.EN_US;
  }
}

const i18n = createI18n({
  locale: detectBrowserLocale(),
  fallbackLocale: Locale.EN_US,
  messages,
  datetimeFormats,
  numberFormats,
  globalInjection: true,
  missingWarn: false,
  fallbackWarn: false,
  legacy: false
});

export default i18n;
