package com.vention.cmsparser;

/**
 * Статус выгрузки скачанного документа в целевую CMS-систему.
 */
public enum CmsStatus {
    /** Документ скачан и ожидает загрузки в CMS. */
    PENDING,
    /** Документ успешно загружен в CMS. */
    UPLOADED,
    /** Во время загрузки документа в CMS произошла ошибка. */
    FAILED
}
