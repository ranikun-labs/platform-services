package com.ranikunlabs.platform.documenthub.application;

import com.ranikunlabs.platform.documenthub.application.port.CreateCategoryCommand;
import com.ranikunlabs.platform.documenthub.application.port.Created;
import com.ranikunlabs.platform.documenthub.application.port.DocumentHubStore;
import com.ranikunlabs.platform.documenthub.application.port.IdGenerator;
import com.ranikunlabs.platform.documenthub.application.port.RenameCategoryCommand;
import com.ranikunlabs.platform.documenthub.domain.AccountId;
import com.ranikunlabs.platform.documenthub.domain.Category;
import com.ranikunlabs.platform.documenthub.domain.CategoryId;
import com.ranikunlabs.platform.documenthub.domain.DisplayText;
import com.ranikunlabs.platform.documenthub.domain.DocumentHubLimits;

import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 카테고리 목록, 생성, 이름 변경, 삭제. */
public final class CategoryService {

    private final DocumentHubStore store;
    private final IdGenerator ids;
    private final Clock clock;
    private final DocumentHubLimits limits;

    public CategoryService(DocumentHubStore store, IdGenerator ids, Clock clock, DocumentHubLimits limits) {
        this.store = Objects.requireNonNull(store, "store");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.limits = Objects.requireNonNull(limits, "limits");
    }

    /** 이름순 전체 목록. */
    public List<Category> list(AccountId accountId) {
        Objects.requireNonNull(accountId, "accountId");
        return store.findCategories(accountId).stream()
                .sorted(Comparator.comparing(category -> category.name().normalized()))
                .toList();
    }

    public Created<Category> create(AccountId accountId, String rawName, String idempotencyKey) {
        Objects.requireNonNull(accountId, "accountId");
        var name = DisplayText.categoryName(rawName);
        var now = ServiceSupport.now(clock);
        var guard = ServiceSupport.duplicateGuard(idempotencyKey, now, "category.create", name.value());
        return ServiceSupport.withFreshIdRetry(() -> store.createCategory(new CreateCategoryCommand(accountId,
                Category.create(new CategoryId(ids.newId()), name, now), guard, limits)));
    }

    public Category rename(AccountId accountId, CategoryId categoryId, String rawName, int expectedVersion) {
        Objects.requireNonNull(accountId, "accountId");
        ServiceSupport.require(categoryId, "categoryId");
        return store.renameCategory(new RenameCategoryCommand(accountId, categoryId,
                ServiceSupport.requireVersion(expectedVersion), DisplayText.categoryName(rawName),
                ServiceSupport.now(clock)));
    }

    /** 비어 있는 카테고리만 지운다. 안에 있는 문서를 함께 지우지 않는다. */
    public void delete(AccountId accountId, CategoryId categoryId, int expectedVersion) {
        Objects.requireNonNull(accountId, "accountId");
        ServiceSupport.require(categoryId, "categoryId");
        store.deleteCategory(accountId, categoryId, ServiceSupport.requireVersion(expectedVersion));
    }
}
