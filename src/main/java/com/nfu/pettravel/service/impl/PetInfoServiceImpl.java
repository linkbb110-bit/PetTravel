package com.nfu.pettravel.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.nfu.pettravel.common.ErrorCode;
import com.nfu.pettravel.dto.PetInfoRequest;
import com.nfu.pettravel.entity.PetInfo;
import com.nfu.pettravel.exception.BusinessException;
import com.nfu.pettravel.enums.VaccineStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Transactional;
import com.nfu.pettravel.mapper.PetInfoMapper;
import com.nfu.pettravel.service.PetInfoService;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;

@Service
public class PetInfoServiceImpl extends ServiceImpl<PetInfoMapper, PetInfo>
        implements PetInfoService {
    private final PetInfoMapper petMapper;
    @Value("${pettravel.members.review-required:false}")
    private boolean reviewRequired;

    public PetInfoServiceImpl(PetInfoMapper petMapper) {
        this.petMapper = petMapper;
    }

    @Override
    public List<PetInfo> listForUser(long userId) {
        return petMapper.selectList(new LambdaQueryWrapper<PetInfo>()
                .eq(PetInfo::getUserId, userId)
                .eq(PetInfo::getIsDeleted, 0)
                .orderByDesc(PetInfo::getCreateTime));
    }

    @Override
    public long createForUser(long userId, PetInfoRequest request) {
        PetInfo pet = toEntity(request);
        pet.setUserId(userId);
        pet.setCreateTime(LocalDateTime.now());
        pet.setUpdateTime(LocalDateTime.now());
        pet.setIsDeleted(0);
        if (petMapper.insert(pet) != 1 || pet.getId() == null) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR);
        }
        return pet.getId();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void updateForUser(long userId, long petId, PetInfoRequest request) {
        PetInfo pet = toEntity(request);
        pet.setId(petId);
        if (petMapper.updateOwned(pet, userId) != 1) {
            throw new BusinessException(ErrorCode.PET_NOT_FOUND);
        }
        if (reviewRequired) {
            // 资料变更先锁宠物，再作废当时的审核版本。
            petMapper.invalidateQualification(petId);
        }
    }

    @Override
    public void deleteForUser(long userId, long petId) {
        if (petMapper.logicalDeleteOwned(petId, userId) != 1) {
            throw new BusinessException(ErrorCode.PET_NOT_FOUND);
        }
    }

    private PetInfo toEntity(PetInfoRequest request) {
        PetInfo pet = new PetInfo();
        pet.setName(request.name());
        pet.setBreed(request.breed());
        pet.setAge(request.age());
        pet.setAvatarUrl(request.avatarUrl());
        pet.setVaccineStatus(reviewRequired ? VaccineStatus.INCOMPLETE : request.vaccineStatus());
        pet.setCharacterTags(request.characterTags());
        return pet;
    }
}
